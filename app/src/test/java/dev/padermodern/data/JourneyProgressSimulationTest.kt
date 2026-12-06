package dev.padermodern.data

import java.time.Instant
import java.time.ZoneId
import java.util.Random
import kotlin.math.*
import org.junit.Assert.assertTrue
import org.junit.Test

// drives a simulated bus along a bent road with noisy, patchy gps and checks that every stop gets announced once,
// in order, shortly after the bus left the stop before it
class JourneyProgressSimulationTest {
    private class Trace(val stops: List<Station>, val depart: DoubleArray, val arrive: DoubleArray, val pos: (Double) -> Pair<Double, Double>,
        val speed: (Double) -> Double, val end: Double)

    private val zone = ZoneId.of("Europe/Berlin")
    private val t0 = Instant.parse("2026-12-01T08:00:00Z").toEpochMilli()

    private fun iso(seconds: Double) = Instant.ofEpochMilli(t0 + (seconds * 1000).toLong()).atZone(zone).iso()

    // road = polyline with random bends, stops sit on it every 250-900 m
    private fun trace(rnd: Random, stopCount: Int, delay: Double, winding: Boolean): Trace {
        val pts = mutableListOf(0.0 to 0.0)
        var heading = rnd.nextDouble() * 2 * PI
        var total = 0.0
        val stopAt = mutableListOf(0.0)
        repeat(stopCount - 1) { stopAt += stopAt.last() + 250 + rnd.nextDouble() * 650 }
        var untilCorner = 150 + rnd.nextDouble() * 250
        while (total < stopAt.last() + 50) {
            val len = 40 + rnd.nextDouble() * 120
            if (winding) heading += (rnd.nextDouble() - 0.5) * 1.6
            else {
                // a town road: nearly straight, a corner every 150-400 m
                heading += (rnd.nextDouble() - 0.5) * 0.15
                untilCorner -= len
                if (untilCorner <= 0) {
                    heading += (if (rnd.nextBoolean()) 1 else -1) * (1.0 + rnd.nextDouble() * 0.6)
                    untilCorner = 150 + rnd.nextDouble() * 250
                }
            }
            val p = pts.last()
            pts += (p.first + cos(heading) * len) to (p.second + sin(heading) * len)
            total += len
        }
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + hypot(pts[i].first - pts[i - 1].first, pts[i].second - pts[i - 1].second)
        fun at(s: Double): Pair<Double, Double> {
            var i = 1
            while (i < cum.size - 1 && cum[i] < s) i++
            val f = ((s - cum[i - 1]) / (cum[i] - cum[i - 1])).coerceIn(0.0, 1.0)
            return (pts[i - 1].first + f * (pts[i].first - pts[i - 1].first)) to (pts[i - 1].second + f * (pts[i].second - pts[i - 1].second))
        }
        // time law: cruise with speed changes, dwell at each stop
        val arrive = DoubleArray(stopCount)
        val depart = DoubleArray(stopCount)
        var t = 0.0
        for (k in 0 until stopCount) {
            arrive[k] = t
            depart[k] = t + if (k == 0 || k == stopCount - 1) 8.0 else 10 + rnd.nextDouble() * 25
            t = depart[k]
            if (k < stopCount - 1) t += (stopAt[k + 1] - stopAt[k]) / (7 + rnd.nextDouble() * 5)
        }
        fun sAt(time: Double): Double {
            for (k in 0 until stopCount - 1) {
                if (time <= depart[k]) return stopAt[k]
                if (time < arrive[k + 1]) {
                    val f = (time - depart[k]) / (arrive[k + 1] - depart[k])
                    return stopAt[k] + (stopAt[k + 1] - stopAt[k]) * (f * f * (3 - 2 * f)) // eases in and out
                }
            }
            return stopAt.last()
        }
        val toLatLon = { m: Pair<Double, Double> -> (51.7 + m.second / 110_574.0) to (8.75 + m.first / (111_320.0 * cos(Math.toRadians(51.7)))) }
        val stops = (0 until stopCount).map { k ->
            val (lat, lon) = toLatLon(at(stopAt[k]))
            Station(id = "s$k", name = "Halt $k", latitude = lat, longitude = lon,
                date = iso(depart[k]), expectedDate = iso(depart[k] + delay))
        }
        return Trace(stops, depart, arrive, { time -> toLatLon(at(sAt(time))) }, { time ->
            (sAt(time + 0.5) - sAt(time - 0.5)).coerceAtLeast(0.0)
        }, depart.last())
    }

    private class Result(var missed: Int = 0, var duplicate: Int = 0, var outOfOrder: Int = 0, var early: Int = 0,
        val late: MutableList<Double> = mutableListOf(), var stops: Int = 0, var runs: Int = 0)

    private fun run(seed: Long, gpsIntervals: DoubleArray, dropouts: Boolean, scheduleOffset: Double, midRoute: Boolean, winding: Boolean, out: Result) {
        val rnd = Random(seed)
        val stopCount = 8 + rnd.nextInt(10)
        val tr = trace(rnd, stopCount, scheduleOffset, winding)
        val engine = JourneyProgress(tr.stops)
        val join = if (midRoute) 2 + rnd.nextInt(3) else 0
        var time = if (midRoute) tr.depart[join] + 3.0 else tr.arrive[0]
        val announced = mutableListOf<Pair<Int, Double>>()
        var blackoutUntil = -1.0
        while (time < tr.end + 20) {
            val (lat, lon) = tr.pos(time)
            if (dropouts && time > blackoutUntil && rnd.nextDouble() < 0.004) blackoutUntil = time + 15 + rnd.nextDouble() * 45
            val dark = time < blackoutUntil
            val network = rnd.nextDouble() < 0.2
            val sigma = if (network) 25.0 else 5.0
            val noisy = lat + rnd.nextGaussian() * sigma / 110_574.0 to lon + rnd.nextGaussian() * sigma / 70_000.0
            val accuracy = (if (network) 30 + rnd.nextInt(30) else 6 + rnd.nextInt(14)).toFloat()
            val fix = if (dark) JourneyFix(noisy.first, noisy.second, accuracy, 31_000, (time * 1000).toLong(), null)
            // network fixes carry no speed
            else JourneyFix(noisy.first, noisy.second, accuracy, 0, (time * 1000).toLong(), if (network) null else tr.speed(time).toFloat())
            val result = engine.update(fix, t0 + (time * 1000).toLong())
            result?.let { a ->
                if (a.id.startsWith("next:")) announced += a.id.removePrefix("next:").toInt() to time
            }
            time += gpsIntervals[rnd.nextInt(gpsIntervals.size)]
        }
        out.runs++
        val seen = mutableSetOf<Int>()
        var lastIndex = -1
        for ((k, at) in announced) {
            if (!seen.add(k)) out.duplicate++
            if (k < lastIndex) out.outOfOrder++
            lastIndex = max(lastIndex, k)
            // the bus announces right after leaving k-1; earlier than that is wrong, later is the lag we measure
            val lag = at - tr.depart[k - 1]
            if (lag < -2) out.early++ else out.late += lag
        }
        // the first announcement after joining mid-route is allowed to cover only what follows the join
        for (k in (join + 1) until stopCount) {
            if (midRoute && k <= join + 1 && k !in seen) continue
            out.stops++
            if (k !in seen) out.missed++
        }
    }

    private fun report(name: String, r: Result): String {
        val sorted = r.late.sorted()
        fun q(p: Double) = if (sorted.isEmpty()) Double.NaN else sorted[(p * (sorted.size - 1)).toInt()]
        return "%-34s runs=%d stops=%d missed=%d (%.1f%%) duplicate=%d outOfOrder=%d early=%d lag p50=%.0fs p90=%.0fs max=%.0fs".format(
            name, r.runs, r.stops, r.missed, 100.0 * r.missed / max(r.stops, 1), r.duplicate, r.outOfOrder, r.early, q(0.5), q(0.9), sorted.lastOrNull() ?: Double.NaN)
    }

    @Test fun everyStopIsAnnouncedOnceAndPromptly() {
        val scenarios = listOf(
            Triple("gps 1 s", doubleArrayOf(1.0), 0.0),
            Triple("gps 1-3 s", doubleArrayOf(1.0, 2.0, 3.0), 0.0),
            Triple("gps 3-5 s (battery saver)", doubleArrayOf(3.0, 4.0, 5.0), 0.0),
            Triple("gps 1-3 s, bus 3 min late", doubleArrayOf(1.0, 2.0, 3.0), 180.0),
        )
        val lines = mutableListOf<String>()
        val results = HashMap<String, Result>()
        for (winding in listOf(false, true)) for ((name, intervals, offset) in scenarios) for ((variant, dropouts, mid) in listOf(
            Triple("", false, false), Triple(" + tunnels", true, false), Triple(" + join mid-route", true, true))) {
            val label = (if (winding) "winding road: " else "") + name + variant
            val result = Result()
            for (seed in 1L..150L) run(seed, intervals, dropouts, offset, mid, winding, result)
            results[label] = result
            lines += report(label, result)
        }
        println("== journey simulation\n" + lines.joinToString("\n"))
        java.io.File("build/journey-sim.txt").apply { parentFile?.mkdirs() }.writeText(lines.joinToString("\n"))
        for ((label, r) in results) {
            // stops passed while the gps was dark or before joining cannot be announced in time, a clean ride must not lose any
            val limit = if ("tunnels" in label || "join" in label) 0.05 else 0.01
            assertTrue("$label: missed ${r.missed} of ${r.stops}", r.missed.toDouble() / r.stops <= limit)
            assertTrue("$label: duplicates", r.duplicate == 0)
            assertTrue("$label: out of order", r.outOfOrder == 0)
            assertTrue("$label: announced before leaving ${r.early} of ${r.stops}", r.early.toDouble() / r.stops <= 0.02)
            assertTrue("$label: median lag ${r.late.sorted()[r.late.size / 2]}s", r.late.sorted()[r.late.size / 2] <= 15.0)
        }
    }
}
