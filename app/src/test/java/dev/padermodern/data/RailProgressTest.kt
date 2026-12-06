package dev.padermodern.data

import org.junit.Assert.*
import org.junit.Test

class RailProgressTest {
    // three stops 3.3 km apart on one meridian, a hop of 3 minutes each, one minute at the middle stop
    private val stops = listOf(
        Station(id = "a", name = "Soest, Bahnhof", platform = "2", latitude = 51.70, longitude = 8.75, date = "2026-12-06T10:00:00+0100"),
        Station(id = "b", name = "Lippstadt, Bustreff Bahnhof", latitude = 51.73, longitude = 8.75, date = "2026-12-06T10:03:00+0100", departure = "2026-12-06T10:04:00+0100"),
        Station(id = "c", name = "Paderborn, Hauptbahnhof", platform = "G2", latitude = 51.76, longitude = 8.75, date = "2026-12-06T10:07:00+0100"),
    )
    private fun leg(product: String? = "REGIONAL_RAIL", name: String = "RB89", s: List<Station> = stops) =
        PartialRoute(clazz = "vehicleRide", stations = s, shortName = name, product = product, type = 1, typeName = "Zug")
    private fun at(time: String) = parseTime("2026-12-06T$time+0100")!!.toInstant().toEpochMilli()
    private val base = at("10:00:00")

    // seconds since 10:00:00 -> a fix at metres along the meridian, moving or standing
    private fun fix(sec: Double, metres: Double, speed: Float?, accuracy: Float = 8f) =
        JourneyFix(51.70 + metres / 110_574.0, 8.75, accuracy, 0, (sec * 1000).toLong() + 1_000_000, speed)
    private fun now(sec: Double) = base + (sec * 1000).toLong()

    private fun rail(engine: RideTracker) = engine as RailProgress

    // one fix per second of a train that stands until [departAt], drives the 3.3 km hop in 180 s, waits a minute at the middle stop
    // and drives the second hop; [lastSecond] ends the feed
    private fun drive(engine: RideTracker, from: Int, to: Int, departAt: Int, log: MutableList<Pair<Int, String>> = mutableListOf()): MutableList<Pair<Int, String>> {
        val hop = 3_317.0
        val v = hop / 180
        for (sec in from..to) {
            val t = sec - departAt
            val (metres, speed) = when {
                t < 0 -> 0.0 to 0f
                t < 180 -> v * t to v.toFloat()
                t < 240 -> hop to 0f
                t < 420 -> hop + v * (t - 240) to v.toFloat()
                else -> 2 * hop to 0f
            }
            engine.update(fix(sec.toDouble(), metres, speed), now(sec.toDouble()))?.let { log += sec to it.id }
        }
        return log
    }

    @Test fun profilesFollowTheVehicleClass() {
        assertEquals(VehicleProfile.Kind.Regional, VehicleProfile.of(leg("REGIONAL_RAIL", "RB89"))?.kind)
        assertEquals(VehicleProfile.Kind.Express, VehicleProfile.of(leg("REGIONAL_RAIL", "RE11"))?.kind)
        assertEquals(VehicleProfile.Kind.Express, VehicleProfile.of(leg("REGIONAL_FAST_RAIL", "RE 6"))?.kind)
        assertEquals(VehicleProfile.Kind.Ice, VehicleProfile.of(leg("HIGHSPEED_RAIL", "51"))?.kind)
        assertEquals(VehicleProfile.Kind.InterCity, VehicleProfile.of(leg("LONG_DISTANCE", "IC 2310"))?.kind)
        assertEquals(VehicleProfile.Kind.SBahn, VehicleProfile.of(leg("SUBURBAN", "S5"))?.kind)
        // sources without a vehicle class
        assertEquals(VehicleProfile.Kind.Regional, VehicleProfile.of(PartialRoute(shortName = "RB 73", typeName = "Zug", type = 6))?.kind)
        assertEquals(VehicleProfile.Kind.Ice, VehicleProfile.of(PartialRoute(shortName = "51", trainLabel = "ICE", typeName = "Zug"))?.kind)
        // buses, trams and walks keep the bus logic
        assertNull(VehicleProfile.of(leg("BUS", "R50")))
        assertNull(VehicleProfile.of(PartialRoute(shortName = "R50", typeName = "Regionalbus", type = 3)))
        assertNull(VehicleProfile.of(PartialRoute(shortName = "4", type = 3)))
        assertNull(VehicleProfile.of(leg("TRAM", "4")))
        assertNull(VehicleProfile.of(PartialRoute(clazz = "walkway", type = 100)))
        assertTrue(RideTracker.forLeg(leg("BUS", "R50")) is JourneyProgress)
        assertTrue(RideTracker.forLeg(leg()) is RailProgress)
    }

    @Test fun aTrainWithoutTimesOrPositionsKeepsTheStopByStopLogic() {
        assertTrue(RideTracker.forLeg(leg(s = stops.map { it.copy(date = null) })) is JourneyProgress)
        assertTrue(RideTracker.forLeg(leg(s = stops.map { it.copy(latitude = 0.0, longitude = 0.0) })) is JourneyProgress)
    }

    @Test fun namesAreSpokenTheWayATrainSaysThem() {
        assertEquals("Soest, Gleis 2", JourneyProgress.spokenRail(stops[0]))
        assertEquals("Lippstadt", JourneyProgress.spokenRail(stops[1]))
        assertEquals("Paderborn Hauptbahnhof, Gleis 2", JourneyProgress.spokenRail(stops[2]))
        assertEquals("Salzkotten-Scharmede", JourneyProgress.spokenRail(Station(name = "Sk-Scharmede, Bahnhof")))
        assertEquals("Paderborn Hauptbahnhof", JourneyProgress.spokenRail(Station(name = "Paderborn Hbf")))
        assertEquals("Gleis 12", JourneyProgress.spokenRail(Station(name = "X", platform = "Gleis 12")).substringAfter(", "))
    }

    @Test fun hopTimeKeepsThePlan() {
        // a hop of 3 km driven in 180 s: starts slow, ends at the planned time
        assertEquals(0.0, RideTimeline.hopSeconds(0.0, 3000.0, 180.0, 0.9), 1e-9)
        assertEquals(180.0, RideTimeline.hopSeconds(3000.0, 3000.0, 180.0, 0.9), 1e-9)
        val times = (0..30).map { RideTimeline.hopSeconds(it * 100.0, 3000.0, 180.0, 0.9) }
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
        // the first 100 m take longer than a tenth of the straight-line pace
        assertTrue(times[1] > 180.0 / 30)
        // a hop no train can drive in that time still gives a straight line
        assertEquals(50.0, RideTimeline.hopSeconds(500.0, 1000.0, 100.0, 0.1), 1e-9)
    }

    @Test fun announcesHalfWayBetweenDepartureAndArrival() {
        val engine = RideTracker.forLeg(leg())
        val log = drive(engine, -20, 440, departAt = 0)
        val next1 = log.single { it.second == "next:1" }.first
        // planned: leaves 10:00:00, arrives 10:03:00, half way at 10:01:30
        assertTrue("announced at $next1 s", next1 in 75..105)
        val next2 = log.single { it.second == "next:2" }.first
        // the hop is 10:04:00 to 10:07:00, so half way at 10:05:30 = 330 s
        assertTrue("last stop announced at $next2 s in $log", next2 in 315..355)
        assertTrue("no duplicates in $log", log.map { it.second }.toSet().size == log.size)
    }

    @Test fun aLateTrainIsAnnouncedLaterByTheDelayItShowed() {
        val engine = RideTracker.forLeg(leg())
        // stands in the station until 10:04:00 (4 min late), then the same ride
        val log = drive(engine, -20, 700, departAt = 240)
        val next1 = log.single { it.second == "next:1" }.first
        assertTrue("announced at $next1 s", next1 in 240 + 75..240 + 105)
        assertTrue("measured about 4 min, got ${rail(engine).delayMillis / 1000.0}", rail(engine).delayMillis in 200_000..280_000)
        assertTrue(rail(engine).measured)
    }

    @Test fun standingInTheStationDoesNotAnnounceWhenTheTimeIsUp() {
        val engine = RideTracker.forLeg(leg())
        val log = drive(engine, -20, 200, departAt = 300)
        assertTrue("nothing before the train moves: $log", log.isEmpty())
        // the clock was held at the planned departure: a late train shows as delay
        assertTrue(rail(engine).delayMillis > 190_000)
    }

    @Test fun withoutAFixTheDelayLastMeasuredKeepsRunning() {
        val engine = RideTracker.forLeg(leg())
        // 4 min late, measured while driving off and until 40 s later, then no position at all
        drive(engine, -20, 240 + 40, departAt = 240)
        var announcedAt: Int? = null
        for (sec in 281..520) engine.tick(now(sec.toDouble()))?.let { if (it.id == "next:1" && announcedAt == null) announcedAt = sec }
        // half way at 4:00 + 1:30 + 4:00 delay = 9:30 = 570 s after 10:00... the hop began at 240 s: due at 240 + 90 s
        assertTrue("announced at $announcedAt", announcedAt != null && announcedAt!! in 240 + 80..240 + 105)
    }

    @Test fun aHopTooShortForAHalfWayPointIsAnnouncedRightAfterLeaving() {
        // 700 m in a minute, no time for a half way point
        val quick = stops.mapIndexed { i, s -> s.copy(latitude = 51.70 + i * 0.0063, date = "2026-12-06T10:0${i}:00+0100", departure = null) }
        val engine = RideTracker.forLeg(leg(s = quick))
        var first: Int? = null
        for (sec in -20..50) {
            val metres = if (sec < 0) 0.0 else minOf(700.0, 700.0 / 60 * sec)
            val speed = if (sec < 0) 0f else 11.7f
            engine.update(fix(sec.toDouble(), metres, speed), now(sec.toDouble()))?.let { if (it.id == "next:1" && first == null) first = sec }
        }
        assertTrue("announced at $first", first != null && first!! in 5..25)
    }

    @Test fun theLastStopGetsAReminderOnALongRide() {
        val ice = listOf(stops[0], stops[2].copy(date = "2026-12-06T10:24:00+0100", platform = "G2"))
        val engine = RideTracker.forLeg(leg("HIGHSPEED_RAIL", "51", ice))
        val log = mutableListOf<Pair<Int, String>>()
        for (sec in -20..1500) {
            val metres = if (sec < 0) 0.0 else minOf(6_700.0, 6_700.0 / 1440 * sec)
            engine.update(fix(sec.toDouble(), metres, if (sec < 0) 0f else 4.65f), now(sec.toDouble()))?.let { log += sec to it.id }
        }
        val ids = log.map { it.second }
        assertEquals(listOf("next:1", "soon:1"), ids.filter { !it.startsWith("arrived") })
        val half = log.first { it.second == "next:1" }.first
        val soon = log.first { it.second == "soon:1" }.first
        assertTrue("half way at $half s (planned 720)", half in 650..800)
        // five minutes before the planned 24:00
        assertTrue("reminder at $soon s", soon in 1090..1200)
    }

    @Test fun arrivalNeedsTheTrainToStandAtTheLastStop() {
        val engine = RideTracker.forLeg(leg())
        val last = stops[2]
        fun lastFix(sec: Double, speed: Float) = JourneyFix(last.latitude, last.longitude, 8f, 0, (sec * 1000).toLong() + 1_000_000, speed)
        // joins at the last stop standing at the time of arrival: needs a few seconds
        val early = at("10:06:50")
        assertNull(engine.update(lastFix(0.0, 0f), early))
        assertFalse(engine.arrived)
        assertEquals("arrived:2", engine.update(lastFix(5.0, 0f), early + 5000)?.id)
        assertTrue(engine.arrived)
        assertNull(engine.update(lastFix(9.0, 0f), early + 9000))
        // passing at speed is not arriving
        val other = RideTracker.forLeg(leg())
        assertNull(other.update(lastFix(0.0, 20f), early))
        assertNull(other.update(lastFix(5.0, 20f), early + 5000))
        assertFalse(other.arrived)
        // standing at a signal at the right place but half an hour too early
        val tooEarly = RideTracker.forLeg(leg())
        tooEarly.update(lastFix(0.0, 0f), at("09:20:00"))
        assertNull(tooEarly.update(lastFix(5.0, 0f), at("09:20:05")))
        assertFalse(tooEarly.arrived)
    }

    @Test fun aNetworkFixCannotMoveTheTrain() {
        val engine = RideTracker.forLeg(leg())
        drive(engine, -20, 0, departAt = 0)
        val before = rail(engine).delayMillis
        assertNull(engine.update(fix(10.0, 4000.0, null, accuracy = 55f), now(10.0)))
        assertEquals(before + 0, rail(engine).delayMillis - 0)
    }

    @Test fun staleOrWildFixesAreIgnored() {
        val engine = RideTracker.forLeg(leg())
        assertNull(engine.update(JourneyFix(51.70, 8.75, 8f, 40_000, 0, 0f), now(0.0)))
        assertFalse(engine.hasGoodFix)
        assertNull(engine.update(JourneyFix(Double.NaN, 8.75, 8f, 0, 0, 0f), now(0.0)))
        assertFalse(engine.hasGoodFix)
    }

    @Test fun aRideThatEndedLongAgoWithoutAPositionClosesTheCompanion() {
        val engine = RideTracker.forLeg(leg())
        drive(engine, -20, 120, departAt = 0)
        assertFalse(engine.arrived)
        engine.tick(at("10:12:00"))
        assertFalse(engine.arrived)
        engine.tick(at("10:30:00"))
        assertTrue(engine.arrived)
    }
}
