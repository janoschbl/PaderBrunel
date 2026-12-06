package dev.padermodern.data

import java.io.File
import java.time.Instant
import java.util.Random
import kotlin.math.*
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Drives simulated trains along the real track of RB89, RE11 and ICE 51 from Soest to Paderborn (the backend's answer of
 * 2026-12-06, geometry and times as the app gets them: no coordinates for the stops in between). The simulated train
 * does not follow the planner's model: its own acceleration per hop, delays that grow or shrink, signal stops, stops that
 * sit up to 100 m off the stop point. The check is how close each announcement comes to the true half way point.
 */
class RailSimulationTest {
    private val file = File("../research/fixtures/plan-soest-paderborn-2026-12-06.json")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // real positions of the stops (Transitous), the app has none of these for the stops in between
    private val real = mapOf(
        "Bad Sassendorf, Bahnhof" to (51.58706 to 8.162317), "Lippstadt, Bustreff Bahnhof" to (51.671047 to 8.349535),
        "Dedinghausen, Bahnhof" to (51.67236 to 8.398281), "Ehringhausen, Bahnhof" to (51.662033 to 8.449527),
        "Geseke, Bahnhof" to (51.64523 to 8.510292), "Salzkotten, Bahnhof" to (51.672874 to 8.600489),
        "Sk-Scharmede, Bahnhof" to (51.71238 to 8.645719),
    )

    private fun legs(): Map<String, PartialRoute> {
        val plan = json.decodeFromString<BPlan>(file.readText())
        val out = LinkedHashMap<String, PartialRoute>()
        for (route in BackendApi.toRoutes(plan, null)) for (leg in route.partialRoutes) if (!leg.isWalk) out.putIfAbsent(leg.shortName!!, leg)
        return out
    }

    private fun ms(date: String?) = parseTime(date)!!.toInstant().toEpochMilli()

    // ---- the simulated train ----

    private class Piece(val t0: Double, val t1: Double, val s0: Double, val s1: Double, val accel: Double) {
        val d = s1 - s0
        val w = t1 - t0
        private val disc = accel * accel * w * w - 4 * accel * d
        private val cruise = if (disc > 0) (accel * w - sqrt(disc)) / 2 else 0.0
        fun s(t: Double): Double {
            if (w <= 0.0 || d == 0.0) return s1
            val x = (t - t0).coerceIn(0.0, w)
            if (disc <= 0 || accel == 0.0) return s0 + d * x / w
            val ramp = cruise / accel
            return s0 + when {
                x <= ramp -> 0.5 * accel * x * x
                x <= w - ramp -> cruise * cruise / (2 * accel) + cruise * (x - ramp)
                else -> d - 0.5 * accel * (w - x) * (w - x)
            }
        }
    }

    private class Scenario(
        val name: String, val gpsIntervals: DoubleArray = doubleArrayOf(1.0), val network: Double = 0.0, val tunnels: Boolean = false,
        val delayStart: Double = 0.0, val drift: ClosedFloatingPointRange<Double> = -0.02..0.04, val signals: Boolean = false,
        val liveDelay: Boolean = false, val blackout: Pair<String, String>? = null, val gpsUntilDeparture: Boolean = false,
        val joinAfter: Int? = null, val viaKnown: Boolean = false, val expectArrival: Boolean = true,
    )

    private inner class Train(val leg: PartialRoute, val sc: Scenario, rnd: Random, val t0: Long) {
        val track = RideTrack.of(decodePolyline(leg.encodedPath!!))!!
        val n = leg.stations.size
        val planArr = DoubleArray(n) { (ms(leg.stations[it].date) - t0) / 1000.0 }
        val planDep = DoubleArray(n) { (ms(leg.stations[it].departure ?: leg.stations[it].date) - t0) / 1000.0 }
        val along = DoubleArray(n)
        val arrA = DoubleArray(n)
        val depA = DoubleArray(n)
        val pieces = ArrayList<Piece>()
        val holds = ArrayList<Pair<Double, Double>>()

        init {
            for (i in 0 until n) {
                val st = leg.stations[i]
                val p = if (i == 0 || i == n - 1) st.latitude to st.longitude else real.getValue(st.name!!)
                along[i] = track.project(p.first, p.second)!!.s + (rnd.nextDouble() * 200 - 100)
                along[i] = along[i].coerceIn(0.0, track.length)
            }
            for (i in 1 until n) if (along[i] < along[i - 1] + 300) along[i] = along[i - 1] + 300
            arrA[0] = planDep[0]
            depA[0] = planDep[0] + sc.delayStart
            for (i in 0 until n - 1) {
                val dist = along[i + 1] - along[i]
                val a = 0.55 + rnd.nextDouble() * 0.55
                val vTop = if (leg.shortName == "51") 70.0 else 40.0
                var w = (planArr[i + 1] - planDep[i]) * (1 + sc.drift.start + rnd.nextDouble() * (sc.drift.endInclusive - sc.drift.start))
                w = max(w, max(2 * sqrt(dist / a) * 1.05, dist / vTop + vTop / a))
                var arrive = depA[i] + w
                if (sc.signals && i > 0 && i < n - 1 && rnd.nextDouble() < 0.5) {
                    // a red signal part way: stop, wait 40-110 s, go on
                    val f = 0.3 + rnd.nextDouble() * 0.4
                    val sh = along[i] + dist * f
                    val hold = 40 + rnd.nextDouble() * 70
                    val split = depA[i] + w * f
                    pieces += Piece(depA[i], split, along[i], sh, a)
                    pieces += Piece(split, split + hold, sh, sh, a)
                    holds += split to split + hold
                    pieces += Piece(split + hold, depA[i] + w + hold, sh, along[i + 1], a)
                    arrive += hold
                } else pieces += Piece(depA[i], arrive, along[i], along[i + 1], a)
                arrA[i + 1] = arrive
                depA[i + 1] = max(planDep[i + 1], arrive + 25)
                if (i + 1 < n - 1) pieces += Piece(arrive, depA[i + 1], along[i + 1], along[i + 1], a)
            }
        }

        fun s(t: Double): Double {
            if (t <= depA[0]) return along[0]
            if (t >= arrA[n - 1]) return along[n - 1]
            val p = pieces.firstOrNull { t < it.t1 && t >= it.t0 } ?: return along[n - 1]
            return p.s(t)
        }

        fun speed(t: Double) = (s(t + 0.5) - s(t - 0.5)).coerceAtLeast(0.0)
    }

    // ---- one ride ----

    private class Outcome(
        val errors: MutableList<Double> = mutableListOf(), var announcements: Int = 0, var expected: Int = 0, var missed: Int = 0,
        var duplicates: Int = 0, var outOfOrder: Int = 0, var late: Int = 0, val lead: MutableList<Double> = mutableListOf(),
        val arrivalLag: MutableList<Double> = mutableListOf(), var earlyArrival: Int = 0, var noArrival: Int = 0, var reminders: Int = 0,
        val delayErrors: MutableList<Double> = mutableListOf(), var runs: Int = 0,
    ) {
        fun add(o: Outcome) {
            errors += o.errors; announcements += o.announcements; expected += o.expected; missed += o.missed; duplicates += o.duplicates
            outOfOrder += o.outOfOrder; late += o.late; lead += o.lead; arrivalLag += o.arrivalLag; earlyArrival += o.earlyArrival
            noArrival += o.noArrival; reminders += o.reminders; delayErrors += o.delayErrors; runs += o.runs
        }
    }

    private fun ride(line: String, sc: Scenario, seed: Long, log: StringBuilder? = null): Outcome {
        val rnd = Random(seed)
        var leg = legs().getValue(line)
        val t0 = ms(leg.stations.first().date)
        val train = Train(leg, sc, rnd, t0)
        if (sc.viaKnown) leg = leg.copy(stations = leg.stations.map { s -> real[s.name]?.let { s.copy(latitude = it.first, longitude = it.second) } ?: s })
        if (sc.liveDelay) {
            // the backend knows the delay at the first stop and the end, and says so
            val shift = sc.delayStart.toLong() * 1000
            leg = leg.copy(stations = leg.stations.mapIndexed { i, s ->
                if (i == 0 || i == train.n - 1) s.copy(expectedDate = parseTime(s.date)!!.plusNanos(shift * 1_000_000).iso()) else s
            })
        }
        val engine = RideTracker.forLeg(leg)
        assertTrue("$line is followed as a train", engine is RailProgress)
        val rail = engine as RailProgress

        val out = Outcome(runs = 1)
        val announced = mutableListOf<Triple<String, Double, Int>>()
        var t = train.depA[0] - 240
        if (sc.joinAfter != null) t = train.depA[sc.joinAfter] + 150.0
        val end = train.arrA[train.n - 1] + 90
        var nextTick = 0.0
        var arrivedAt: Double? = null
        var dark = 0.0
        val blackStart = sc.blackout?.let { b -> train.arrA[leg.stations.indexOfFirst { it.name == b.first }.let { if (it < 0) 0 else it }] }
        val blackEnd = sc.blackout?.let { b -> train.depA[leg.stations.indexOfFirst { it.name == b.second }.let { if (it < 0) 0 else it }] }
        while (t < end && arrivedAt == null) {
            val now = t0 + (t * 1000).toLong()
            val s = train.s(t)
            val onPlatform = t < train.depA[0] - 40
            val position = if (onPlatform) train.track.pointAt(train.along[0] - 30.0) else train.track.pointAt(s)
            val lateral = 25.0.takeIf { onPlatform } ?: 3.0
            val network = sc.network > 0 && rnd.nextDouble() < sc.network
            val sigma = if (network) 25.0 else 6.0
            if (sc.tunnels && t > dark && rnd.nextDouble() < 0.003) dark = t + 10 + rnd.nextDouble() * 50
            val inBlackout = blackStart != null && t >= blackStart && t < blackEnd!!
            val noFix = t < dark || inBlackout || (sc.gpsUntilDeparture && t > train.depA[0] + 120)
            val result = if (noFix) {
                if (t >= nextTick) { nextTick = t + 3; engine.tick(now) } else null
            } else {
                val acc = (if (network) 30 + rnd.nextInt(30) else 5 + rnd.nextInt(14)).toFloat()
                val speed = if (onPlatform) 0.0 else train.speed(t)
                val fix = JourneyFix(
                    position.first + (rnd.nextGaussian() * sigma + lateral) / 110_574.0,
                    position.second + rnd.nextGaussian() * sigma / (111_320.0 * cos(Math.toRadians(51.6))), acc, 0, (t * 1000).toLong() + 5_000_000,
                    if (network) null else (speed + rnd.nextGaussian() * 0.25).coerceAtLeast(0.0).toFloat(),
                )
                engine.update(fix, now)
            }
            result?.let { a ->
                announced += Triple(a.id, t, 0)
                if (a.id.startsWith("arrived:")) arrivedAt = t
            }
            t += sc.gpsIntervals[rnd.nextInt(sc.gpsIntervals.size)]
            if (!noFix && rail.measured && t > train.depA[0] + 300) {
                // how far the delay in use is from the true delay of the train at this moment
                val next = (1 until train.n).firstOrNull { train.arrA[it] > t }
                if (next != null) out.delayErrors += abs(rail.delayMillis / 1000.0 - (train.arrA[next] - train.planArr[next]))
            }
        }
        // checks
        val seen = mutableSetOf<Int>()
        var lastNext = 0
        // joining half a hop in, the stop the train is about to reach may already count as passed when its position is only estimated
        val first = if (sc.joinAfter != null) sc.joinAfter + (if (sc.viaKnown) 1 else 2) else 1
        for ((id, at, _) in announced) {
            if (id.startsWith("next:")) {
                val k = id.removePrefix("next:").toInt()
                out.announcements++
                if (!seen.add(k)) out.duplicates++
                if (k < lastNext) out.outOfOrder++
                lastNext = max(lastNext, k)
                val mid = (train.depA[k - 1] + train.arrA[k]) / 2
                val hop = train.arrA[k] - train.depA[k - 1]
                // a hop too short for a half way point is announced right after it began
                val target = if (hop < 150) train.depA[k - 1] + 10 else mid
                if (at > train.arrA[k]) out.late++ else out.lead += train.arrA[k] - at
                log?.appendLine("  next:$k ${leg.stations[k].name}  announced %+.0fs vs true half way (%.0f s hop)".format(at - target, hop))
                out.errors += at - target
            }
            if (id.startsWith("soon:")) { out.reminders++; log?.appendLine("  soon:${id.removePrefix("soon:")} at %.0f s before arrival".format(train.arrA[train.n - 1] - at)) }
        }
        for (k in first until train.n) {
            out.expected++
            if (k !in seen) out.missed++
        }
        if (arrivedAt == null) { if (sc.expectArrival) out.noArrival++ } else {
            val lag = arrivedAt!! - train.arrA[train.n - 1]
            if (lag < 0) out.earlyArrival++ else out.arrivalLag += lag
        }
        log?.appendLine("  arrival lag %s, delay in use at the end %.0f s (true %.0f s)".format(
            arrivedAt?.let { "%.0f s".format(it - train.arrA[train.n - 1]) } ?: "none", rail.delayMillis / 1000.0, train.arrA[train.n - 1] - train.planArr[train.n - 1]))
        return out
    }

    private fun q(values: List<Double>, p: Double) = if (values.isEmpty()) Double.NaN else values.sorted()[(p * (values.size - 1)).toInt()]

    private fun line(name: String, o: Outcome) = ("%-44s runs=%3d announcements=%4d missed=%d dup=%d order=%d afterArrival=%d | |error| p50=%3.0fs p90=%3.0fs max=%3.0fs | " +
        "lead min=%3.0fs | arrival lag p50=%2.0fs max=%2.0fs early=%d none=%d | delay error p50=%3.0fs p90=%3.0fs").format(
        name, o.runs, o.announcements, o.missed, o.duplicates, o.outOfOrder, o.late,
        q(o.errors.map { abs(it) }, 0.5), q(o.errors.map { abs(it) }, 0.9), q(o.errors.map { abs(it) }, 1.0),
        o.lead.minOrNull() ?: Double.NaN, q(o.arrivalLag, 0.5), q(o.arrivalLag, 1.0), o.earlyArrival, o.noArrival,
        q(o.delayErrors, 0.5), q(o.delayErrors, 0.9))

    // ---- tests ----

    @Test fun realLegsAreFollowedAsTrainsWithTheirOwnProfile() {
        assumeTrue("fixture not present", file.exists())
        val legs = legs()
        assertEquals(VehicleProfile.Kind.Regional, VehicleProfile.of(legs.getValue("RB89"))?.kind)
        assertEquals(VehicleProfile.Kind.Express, VehicleProfile.of(legs.getValue("RE11"))?.kind)
        assertEquals(VehicleProfile.Kind.Ice, VehicleProfile.of(legs.getValue("51"))?.kind)
        for (l in legs.values) assertTrue(RideTracker.forLeg(l) is RailProgress)
        // the backend stops in between have no position and arrive with a departure time
        val rb = legs.getValue("RB89")
        assertEquals(9, rb.stations.size)
        assertTrue(rb.stations.subList(1, 8).all { it.latitude == 0.0 })
        assertNotNull(rb.stations[1].departure)
    }

    @Test fun stopsWithoutPositionLandWhereTheyAre() {
        assumeTrue("fixture not present", file.exists())
        val rb = legs().getValue("RB89")
        val track = RideTrack.of(decodePolyline(rb.encodedPath!!))!!
        val arr = LongArray(rb.stations.size) { ms(rb.stations[it].date) }
        val dep = LongArray(rb.stations.size) { ms(rb.stations[it].departure ?: rb.stations[it].date) }
        fun errors(stations: List<Station>): List<Double> {
            val along = RideTimeline.alongOf(stations, arr, dep, track, VehicleProfile.REGIONAL)!!.first
            assertTrue(along.toList().zipWithNext().all { (a, b) -> b >= a })
            return stations.indices.drop(1).dropLast(1).map { i ->
                val p = real.getValue(stations[i].name!!)
                abs(along[i] - track.project(p.first, p.second)!!.s)
            }
        }
        val estimated = errors(rb.stations)
        val placed = errors(rb.stations.map { s -> real[s.name]?.let { s.copy(latitude = it.first, longitude = it.second) } ?: s })
        println("== stop placement RB89 (${"%.1f".format(track.length / 1000)} km): error per stop in m, by timetable only ${estimated.map { it.roundToInt() }}, with positions ${placed.map { it.roundToInt() }}")
        assertTrue("estimated by time: $estimated", estimated.max() < 4500.0)
        assertTrue("with positions: $placed", placed.max() < 1.0)
    }

    @Test fun announcesHalfWayInTimeFromAMeasuredDelay() {
        assumeTrue("fixture not present", file.exists())
        val scenarios = listOf(
            Scenario("on time, gps 1 s"),
            Scenario("+4 min at start, backend does not know", delayStart = 240.0),
            Scenario("+4 min at start, backend knows", delayStart = 240.0, liveDelay = true),
            Scenario("+3 min, losing 8% per hop, signals", delayStart = 180.0, drift = 0.0..0.08, signals = true),
            Scenario("recovering 8% per hop", delayStart = 240.0, drift = -0.08..-0.01),
            Scenario("gps 1-5 s, 20% network fixes, tunnels", gpsIntervals = doubleArrayOf(1.0, 2.0, 3.0, 5.0), network = 0.2, tunnels = true, delayStart = 120.0),
            Scenario("no fix Geseke to Salzkotten, +2 min", delayStart = 120.0, blackout = "Geseke, Bahnhof" to "Salzkotten, Bahnhof"),
            Scenario("gps only until 2 min after departure, +4 min", delayStart = 240.0, gpsUntilDeparture = true, expectArrival = false),
            Scenario("joins moving after Lippstadt, +3 min", delayStart = 180.0, joinAfter = 2),
            Scenario("stops placed (new backend), +4 min", delayStart = 240.0, viaKnown = true),
            Scenario("stops placed, +3 min, losing 8%, signals", delayStart = 180.0, drift = 0.0..0.08, signals = true, viaKnown = true),
            Scenario("stops placed, gps 1-5 s, network, tunnels", gpsIntervals = doubleArrayOf(1.0, 2.0, 3.0, 5.0), network = 0.2, tunnels = true, delayStart = 120.0, viaKnown = true),
            Scenario("stops placed, joins moving after Lippstadt", delayStart = 180.0, joinAfter = 2, viaKnown = true),
        )
        val lines = mutableListOf<String>()
        val all = LinkedHashMap<String, Outcome>()
        for (line in listOf("RB89", "RE11", "51")) for (sc in scenarios) {
            if (line == "51" && (sc.blackout != null || sc.joinAfter != null || sc.signals)) continue
            if (line == "RE11" && (sc.blackout != null || sc.joinAfter != null)) continue
            val o = Outcome()
            for (seed in 1L..40L) o.add(ride(line, sc, seed))
            all["$line ${sc.name}"] = o
            lines += line("$line ${sc.name}", o)
        }
        println("== train simulation\n" + lines.joinToString("\n"))
        File("build").mkdirs()
        File("build/rail-sim.txt").writeText(lines.joinToString("\n"))
        for ((name, o) in all) {
            assertEquals("$name: duplicates", 0, o.duplicates)
            assertEquals("$name: out of order", 0, o.outOfOrder)
            assertEquals("$name: announced after the train arrived", 0, o.late)
            assertEquals("$name: arrival announced before the train stopped", 0, o.earlyArrival)
            assertEquals("$name: arrival not detected", 0, o.noArrival)
            assertTrue("$name: missed ${o.missed} of ${o.expected}", o.missed == 0)
            assertTrue("$name: lead ${o.lead.min()}", o.lead.min() >= if ("placed" in name) 20.0 else 10.0)
        }
    }

    @Test fun printsOneRide() {
        assumeTrue("fixture not present", file.exists())
        val sb = StringBuilder()
        for (line in listOf("RB89", "RE11", "51")) {
            sb.appendLine("== $line, +4 min at start, gps 1 s (seed 7)")
            ride(line, Scenario("x", delayStart = 240.0), 7, sb)
        }
        println(sb)
        File("build").mkdirs()
        File("build/rail-sim-rides.txt").writeText(sb.toString())
    }
}
