package dev.padermodern.data

import org.junit.Assert.*
import org.junit.Test

class JourneyProgressTest {
    private val stops = listOf(
        Station(id = "a", name = "Start", latitude = 51.7, longitude = 8.75),
        Station(id = "b", name = "Detmolder Tor", platform = "1", latitude = 51.705, longitude = 8.75),
        Station(id = "c", name = "Cheruskerstr.", latitude = 51.71, longitude = 8.75),
    )
    private fun fix(lat: Double, elapsed: Long, accuracy: Float = 10f, age: Long = 0, speed: Float? = 0f) =
        JourneyFix(lat, 8.75, accuracy, age, elapsed, speed)
    private fun acquire(engine: JourneyProgress, index: Int, elapsed: Long = 0) {
        assertNull(engine.update(fix(stops[index].latitude, elapsed), 0))
        engine.update(fix(stops[index].latitude, elapsed + 4_000), 0)
    }

    @Test fun announcesNextOnceAfterLeavingConfirmedStop() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        val next = engine.update(fix(51.702, 8_000), 0)
        assertEquals("next:1", next?.id)
        assertTrue(next!!.text.contains("Detmolder Tor, Steig 1"))
        assertNull(engine.update(fix(51.7022, 12_000), 0))
    }

    @Test fun warnsOnPreviousStopDepartureNotAtDestination() {
        val engine = JourneyProgress(stops)
        acquire(engine, 1)
        val next = engine.update(fix(51.707, 8_000), 0)
        assertTrue(next!!.text.contains("Hier steigst du aus"))
        assertTrue(next.text.contains("Cheruskerstraße"))
        assertFalse(engine.arrived)
    }

    @Test fun arrivalRequiresTwoDistinctSlowFixes() {
        val engine = JourneyProgress(stops)
        assertNull(engine.update(fix(51.71, 0), 0))
        assertNull(engine.update(fix(51.71, 0), 0))
        assertFalse(engine.arrived)
        val arrival = engine.update(fix(51.71, 4_000), 0)
        assertEquals("arrived:2", arrival?.id)
        assertTrue(engine.arrived)
        assertNull(engine.update(fix(51.71, 8_000), 0))
    }

    @Test fun passingDestinationAtSpeedIsNotArrival() {
        val engine = JourneyProgress(stops)
        engine.update(fix(51.71, 0, speed = 10f), 0)
        assertNull(engine.update(fix(51.71, 4_000, speed = 10f), 0))
        assertFalse(engine.arrived)
    }

    @Test fun unknownSpeedDoesNotProveArrival() {
        val engine = JourneyProgress(stops)
        engine.update(fix(51.71, 0, speed = null), 0)
        assertNull(engine.update(fix(51.71, 4_000, speed = null), 0))
        assertFalse(engine.arrived)
    }

    @Test fun staleOrInaccurateLocationsCannotAcquireAStop() {
        val engine = JourneyProgress(stops)
        engine.update(fix(51.7, 0), 0)
        engine.update(fix(51.7, 4_000, age = 31_000), 0)
        engine.update(fix(51.7, 8_000, accuracy = 100f), 0)
        assertNull(engine.nextStopIndex)
        assertFalse(engine.hasGoodFix)
    }

    @Test fun futureOrInvalidFixIsRejected() {
        for (bad in listOf(fix(51.7, 0, age = -1), fix(Double.NaN, 0), fix(91.0, 0), fix(51.7, 0, accuracy = Float.NaN))) {
            val engine = JourneyProgress(stops)
            engine.update(bad, 0)
            assertFalse(engine.hasGoodFix)
        }
    }

    @Test fun nearbyUnrelatedPositionDoesNotInventProgress() {
        val engine = JourneyProgress(stops)
        engine.update(fix(51.75, 0), 0)
        engine.update(fix(51.75, 4_000), 0)
        assertNull(engine.nextStopIndex)
    }

    @Test fun noBacktrackingWhenGpsJumpsToPreviousStop() {
        val engine = JourneyProgress(stops)
        acquire(engine, 1)
        engine.update(fix(51.7, 8_000), 0)
        engine.update(fix(51.7, 12_000), 0)
        assertEquals(2, engine.nextStopIndex)
    }

    @Test fun missingStopCoordinatesAreNotDeviceCoordinates() {
        val engine = JourneyProgress(stops.map { it.copy(latitude = 0.0, longitude = 0.0) })
        engine.update(fix(51.7, 0), 0)
        engine.update(fix(51.7, 4_000), 0)
        assertNull(engine.nextStopIndex)
    }

    @Test fun initialStopMustBePlausibleForJourneyTime() {
        val engine = JourneyProgress(stops.map { it.copy(date = "2026-10-23T10:00:00+0200") })
        val now = parseTime("2026-10-23T15:00:00+0200")!!.toInstant().toEpochMilli()
        engine.update(fix(51.7, 0), now)
        engine.update(fix(51.7, 4_000), now)
        assertNull(engine.nextStopIndex)
    }

    @Test fun platformPrefixIsNotDuplicated() {
        assertEquals("Detmolder Tor, Steig 1", JourneyProgress.spoken(stops[1].copy(platform = "Steig 1")))
        assertEquals("Detmolder Tor, Gleis 2", JourneyProgress.spoken(stops[1].copy(platform = "Gleis 2")))
    }

    @Test fun refreshedDelayIsUsedDuringInitialStopAcquisition() {
        val old = stops.map { it.copy(date = "2026-10-23T10:00:00+0200") }
        val engine = JourneyProgress(old)
        val now = parseTime("2026-10-23T11:00:00+0200")!!.toInstant().toEpochMilli()
        engine.refreshStops(old.map { it.copy(expectedDate = "2026-10-23T11:00:00+0200") })
        engine.update(fix(51.7, 0), now)
        engine.update(fix(51.7, 4_000), now)
        assertEquals(1, engine.nextStopIndex)
    }

    @Test fun reacquisitionSkipsMissedStopsWithoutPlayingBacklog() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        engine.update(fix(51.704, 8_000, age = 45_000), 0)
        engine.update(fix(51.71, 12_000), 0)
        val arrival = engine.update(fix(51.71, 16_000), 0)
        assertEquals("arrived:2", arrival?.id)
        assertTrue(engine.arrived)
    }

    @Test fun matchedBusCanAdvanceButNeverProveArrival() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        val announcement = engine.confirmBusNextStop(2)
        assertEquals("next:2", announcement?.id)
        assertTrue(announcement!!.text.contains("Hier steigst du aus"))
        assertFalse(engine.arrived)
        assertNull(engine.confirmBusNextStop(2))
        assertNull(engine.confirmBusNextStop(1))
        assertNull(engine.confirmBusNextStop(3))
    }

    @Test fun busCannotInventInitialProgressOrCanceledStop() {
        val engine = JourneyProgress(stops)
        assertNull(engine.confirmBusNextStop(1))
        acquire(engine, 0)
        engine.refreshStops(stops.mapIndexed { index, stop -> stop.copy(canceled = index == 2) })
        assertNull(engine.confirmBusNextStop(2))
    }

    // stops 555 m apart on one meridian, timed one minute apart
    private val timed = stops.mapIndexed { i, stop -> stop.copy(date = "2026-10-23T10:0$i:00+0200") }
    private fun at(time: String) = parseTime("2026-10-23T$time+0200")!!.toInstant().toEpochMilli()

    @Test fun sparseFixesCannotSkipAStop() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        assertEquals("next:1", engine.update(fix(51.704, 8_000, speed = 20f), 0)?.id)
        // 5 s between fixes at 20 m/s: they straddle stop 1 at 110 m and 90 m, none is near it
        val next = engine.update(fix(51.7058, 13_000, speed = 20f), 0)
        assertEquals("next:2", next?.id)
        assertTrue(next!!.text.contains("Hier steigst du aus"))
    }

    @Test fun oneNoisyFixOnTheWayInIsNotLeaving() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        engine.update(fix(51.7013, 8_000, speed = 6f), 0)
        engine.update(fix(51.7013, 9_000, speed = 6f), 0) // announces next:1, leaving stop 0 is certain at 140 m
        // approaching stop 1: a single fix 40 m away that looks like leaving, the next one is back at 25 m
        assertNull(engine.update(fix(51.7046, 20_000, speed = 5f), 0))
        assertNull(engine.update(fix(51.7048, 22_000, speed = 5f), 0))
        assertNull(engine.update(fix(51.7047, 24_000, speed = 5f), 0))
        assertNull(engine.update(fix(51.70515, 26_000, speed = 3f), 0))
        assertEquals(2, engine.nextStopIndex)
        assertNull(engine.update(fix(51.70535, 28_000, speed = 2f), 0))
    }

    @Test fun networkFixesCannotMoveTheRideOn() {
        val engine = JourneyProgress(stops)
        acquire(engine, 0)
        assertNull(engine.update(fix(51.7052, 8_000, accuracy = 45f, speed = null), 0))
        assertNull(engine.update(fix(51.7052, 12_000, accuracy = 45f, speed = null), 0))
        assertEquals(1, engine.nextStopIndex)
    }

    @Test fun movesOnlyToTheNextStopNotOneThatLooksNearOnALoop() {
        // the route returns to within 40 m of the start before it reaches stop 2
        val loop = listOf(stops[0], stops[1].copy(latitude = 51.705, longitude = 8.7595), stops[1].copy(id = "d", latitude = 51.7003, longitude = 8.7502), stops[2])
        val engine = JourneyProgress(loop)
        acquire(engine, 0)
        engine.update(fix(51.7003, 8_000, speed = 8f).copy(longitude = 8.7502), 0)
        engine.update(fix(51.7004, 10_000, speed = 8f).copy(longitude = 8.7502), 0)
        assertEquals(1, engine.nextStopIndex)
    }

    private fun acquireAt(engine: JourneyProgress, now: Long) {
        engine.update(fix(51.7, 0), now)
        engine.update(fix(51.7, 4_000), now + 4_000)
    }

    @Test fun timetableAnnouncesWhenNoFixArrives() {
        val engine = JourneyProgress(timed)
        acquireAt(engine, at("10:00:00"))
        assertEquals(1, engine.nextStopIndex)
        assertNull(engine.tick(at("10:00:20")))
        // stop 0 is due at 10:00, the bus counts as gone 30 s later
        assertEquals("next:1", engine.tick(at("10:00:35"))?.id)
        assertNull(engine.tick(at("10:00:40")))
        // stop 1 (10:01) counts as passed a minute later and gone after 30 s more, the last stop is only arrived at by position
        val last = engine.tick(at("10:02:10"))
        assertEquals("next:2", last?.id)
        assertTrue(last!!.text.contains("Hier steigst du aus"))
        assertNull(engine.tick(at("10:30:00")))
        assertFalse(engine.arrived)
    }

    @Test fun goodFixesSilenceTheTimetable() {
        val engine = JourneyProgress(timed)
        acquireAt(engine, at("10:00:00"))
        engine.update(fix(51.7, 40_000), at("10:00:40"))
        // the bus still stands at stop 0 with a fix every few seconds, the timetable alone would announce
        assertNull(engine.update(fix(51.7, 45_000), at("10:00:45")))
        assertNull(engine.tick(at("10:00:50")))
    }

    @Test fun startingBetweenStopsAfterAMovingFixOnTheLine() {
        val engine = JourneyProgress(timed)
        val noon = at("10:00:30")
        // between stop 0 (10:00) and 1 (10:01), 10 m beside the road
        val onRoad = JourneyFix(51.7027, 8.7501, 10f, 0, 0, 9f)
        assertNull(engine.update(onRoad, noon))
        assertNull(engine.nextStopIndex)
        val announcement = engine.update(onRoad.copy(latitude = 51.7032, elapsedMillis = 4_000), noon + 4_000)
        assertEquals(1, engine.nextStopIndex)
        assertEquals("next:1", announcement?.id)
    }

    @Test fun startingBetweenStopsNeedsTheTimetableToAgree() {
        val engine = JourneyProgress(timed)
        val late = at("12:00:00")
        engine.update(JourneyFix(51.7027, 8.7501, 10f, 0, 0, 9f), late)
        engine.update(JourneyFix(51.7032, 8.7501, 10f, 0, 4_000, 9f), late + 4_000)
        assertNull(engine.nextStopIndex)
    }
}
