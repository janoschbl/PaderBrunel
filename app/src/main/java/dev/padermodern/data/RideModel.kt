package dev.padermodern.data

import kotlin.math.*

/** The line a rail ride drives along, as a polyline with arc length. Positions on it are metres from the start. */
class RideTrack private constructor(private val lat: DoubleArray, private val lon: DoubleArray) {
    private val cum = DoubleArray(lat.size)
    private val kx = DoubleArray(lat.size - 1)

    init {
        for (i in 1 until lat.size) {
            kx[i - 1] = cos(Math.toRadians((lat[i - 1] + lat[i]) / 2)) * 111_320.0
            cum[i] = cum[i - 1] + hypot((lon[i] - lon[i - 1]) * kx[i - 1], (lat[i] - lat[i - 1]) * KY)
        }
    }

    val length: Double get() = cum.last()

    class Hit(val s: Double, val lateral: Double)

    /** The nearest point on the line between arc positions [from] and [to]. */
    fun project(latitude: Double, longitude: Double, from: Double = 0.0, to: Double = length): Hit? {
        var best: Hit? = null
        for (i in 0 until lat.size - 1) {
            if (cum[i + 1] < from || cum[i] > to) continue
            val len = cum[i + 1] - cum[i]
            if (len <= 0.0) continue
            val x2 = (lon[i + 1] - lon[i]) * kx[i]
            val y2 = (lat[i + 1] - lat[i]) * KY
            val px = (longitude - lon[i]) * kx[i]
            val py = (latitude - lat[i]) * KY
            val t = ((px * x2 + py * y2) / (len * len)).coerceIn(0.0, 1.0)
            val d = hypot(px - t * x2, py - t * y2)
            if (best == null || d < best.lateral) best = Hit(cum[i] + t * len, d)
        }
        return best
    }

    /** Latitude and longitude of the point [s] metres along the line. */
    fun pointAt(s: Double): Pair<Double, Double> {
        val x = s.coerceIn(0.0, length)
        var i = 0
        while (i < lat.size - 2 && cum[i + 1] < x) i++
        val f = if (cum[i + 1] > cum[i]) (x - cum[i]) / (cum[i + 1] - cum[i]) else 0.0
        return (lat[i] + f * (lat[i + 1] - lat[i])) to (lon[i] + f * (lon[i + 1] - lon[i]))
    }

    companion object {
        private const val KY = 110_574.0

        fun of(points: List<Pair<Double, Double>>): RideTrack? {
            val kept = ArrayList<Pair<Double, Double>>()
            for (p in points) {
                if (!p.first.isFinite() || !p.second.isFinite() || (p.first == 0.0 && p.second == 0.0)) continue
                if (kept.isEmpty() || kept.last() != p) kept += p
            }
            if (kept.size < 2) return null
            val track = RideTrack(DoubleArray(kept.size) { kept[it].first }, DoubleArray(kept.size) { kept[it].second })
            return track.takeIf { it.length > 50.0 }
        }
    }
}

/**
 * The timetable of one ride laid onto its [RideTrack]: where each stop sits on the line and when a train that keeps the
 * plan is at every point. Between two stops the train is modelled with the vehicle's own acceleration and braking and a
 * constant cruise speed, so a position in the first few hundred metres after a stop still gives a usable time.
 */
class RideTimeline(
    val arrival: LongArray, val departure: LongArray, val along: DoubleArray, private val acceleration: Double,
    /** Which stops have a real position. The others sit where the timetable puts them, which can be off by kilometres. */
    private val placed: BooleanArray = BooleanArray(along.size) { true },
) {
    /** True where the timetable time of a position can be trusted: between two placed stops, or near one. */
    fun sure(s: Double): Boolean {
        var i = 0
        while (i < along.size - 2 && along[i + 1] <= s) i++
        return (placed[i] && placed[i + 1]) || (placed[i] && s - along[i] < SURE_NEAR_M) || (placed[i + 1] && along[i + 1] - s < SURE_NEAR_M)
    }

    /** Planned time (epoch ms) at which the ride is at arc position [s]. */
    fun plannedAt(s: Double): Long {
        if (s <= along.first()) return departure.first()
        if (s >= along.last()) return arrival.last()
        var i = 0
        while (i < along.size - 2 && along[i + 1] <= s) i++
        val d = along[i + 1] - along[i]
        if (d < 1.0) return departure[i]
        val w = (arrival[i + 1] - departure[i]) / 1000.0
        return departure[i] + (hopSeconds(s - along[i], d, w, acceleration) * 1000).toLong()
    }

    companion object {
        private const val SURE_NEAR_M = 800.0

        /** Seconds after leaving a stop at which a train is [u] metres on, over a hop of [d] metres that it drives in [w] seconds. */
        fun hopSeconds(u: Double, d: Double, w: Double, a: Double): Double {
            if (d <= 0.5 || w <= 0.0) return 0.0
            val x = u.coerceIn(0.0, d)
            val disc = a * a * w * w - 4 * a * d
            // too tight for this vehicle, the plan is nearly a straight line then
            if (disc <= 0.0) return w * x / d
            val cruise = (a * w - sqrt(disc)) / 2
            val ramp = cruise * cruise / (2 * a)
            return when {
                x <= ramp -> sqrt(2 * x / a)
                x <= d - ramp -> cruise / a + (x - ramp) / cruise
                else -> w - sqrt(2 * (d - x) / a)
            }
        }

        private fun located(s: Station) = s.latitude != 0.0 && s.longitude != 0.0 && s.latitude.isFinite() && s.longitude.isFinite()

        /**
         * Arc position of every stop. Stops with coordinates are projected onto the line, the others (the backend sends
         * none for the stops in between) get a share of the distance between their neighbours by their running time.
         * Null when fewer than two stops can be placed.
         */
        fun alongOf(stops: List<Station>, arrival: LongArray, departure: LongArray, track: RideTrack, profile: VehicleProfile): Pair<DoubleArray, BooleanArray>? {
            val anchors = ArrayList<Pair<Int, Double>>()
            for (i in stops.indices) {
                if (!located(stops[i])) continue
                val hit = track.project(stops[i].latitude, stops[i].longitude)?.takeIf { it.lateral <= ANCHOR_M } ?: continue
                if (anchors.isEmpty() || hit.s >= anchors.last().second) anchors += i to hit.s
            }
            if (anchors.size < 2) return null
            fun run(k: Int) = (arrival[k + 1] - departure[k]) / 1000.0
            val out = DoubleArray(stops.size)
            for ((i, s) in anchors) out[i] = s
            for (a in 0 until anchors.size - 1) {
                val (i, si) = anchors[a]
                val (j, sj) = anchors[a + 1]
                if (j == i + 1) continue
                val shares = share(DoubleArray(j - i) { run(i + it) }, sj - si, profile)
                var acc = si
                for (k in i + 1 until j) { acc += shares[k - i - 1]; out[k] = acc }
            }
            val (first, firstS) = anchors.first()
            if (first > 0) {
                val shares = share(DoubleArray(first) { run(it) }, null, profile)
                var acc = firstS
                for (k in first - 1 downTo 0) { acc -= shares[k]; out[k] = max(0.0, acc) }
            }
            val (last, lastS) = anchors.last()
            if (last < stops.lastIndex) {
                val shares = share(DoubleArray(stops.lastIndex - last) { run(last + it) }, null, profile)
                var acc = lastS
                for (k in last + 1..stops.lastIndex) { acc += shares[k - last - 1]; out[k] = min(track.length, acc) }
            }
            val placed = BooleanArray(stops.size)
            for ((i, _) in anchors) placed[i] = true
            return out to placed
        }

        private const val ANCHOR_M = 600.0

        // distance a train covers in a hop of [w] seconds at cruise speed [v]; capped where the vehicle cannot reach [v]
        private fun covered(v: Double, w: Double, a: Double): Double {
            if (w <= 0.0) return 0.0
            val c = min(v, a * w / 2)
            return c * (w - c / a)
        }

        // each hop's share of [total] metres by the time it needs, with the cruise speed fitted so that the shares add up
        private fun share(hops: DoubleArray, total: Double?, profile: VehicleProfile): DoubleArray {
            val a = profile.acceleration
            fun sum(v: Double) = hops.sumOf { covered(v, it, a) }
            var v = profile.maxSpeed * 0.6
            if (total != null && sum(1.0) > 0.0) {
                var lo = 1.0
                var hi = profile.maxSpeed
                if (sum(hi) <= total) v = hi
                else repeat(40) { v = (lo + hi) / 2; if (sum(v) < total) lo = v else hi = v }
            }
            val parts = DoubleArray(hops.size) { covered(v, hops[it], a) }
            val s = parts.sum()
            if (total == null) return parts
            return if (s > 0.0) DoubleArray(parts.size) { parts[it] * total / s } else DoubleArray(parts.size) { total / parts.size }
        }
    }
}
