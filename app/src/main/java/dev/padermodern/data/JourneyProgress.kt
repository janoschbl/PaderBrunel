package dev.padermodern.data

import kotlin.math.*

data class JourneyFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val ageMillis: Long,
    val elapsedMillis: Long,
    val speed: Float? = null,
)

data class JourneyAnnouncement(val id: String, val text: String)

/**
 * Follows a ride from three sources. The path between two fixes passing a stop marks it as reached, so sparse or jumpy
 * fixes cannot skip it. The timetable with live delay carries the ride through tunnels and bad fixes. Only the dwell
 * at the last stop proves arrival.
 */
class JourneyProgress(private var stops: List<Station>) : RideTracker {
    override var nextStopIndex: Int? = null; private set
    override var arrived = false; private set
    override var hasGoodFix = false; private set
    private var reached = -1
    private var candidate = -1
    private var candidateSince = 0L
    private var announcedNext = -1
    private var previous: JourneyFix? = null
    private var closest = Double.MAX_VALUE
    private var lastEvidence = Long.MIN_VALUE / 2
    private var awaySince = -1L
    private var joinStop = -1
    private var joinSince = 0L

    override fun refreshStops(updated: List<Station>) {
        if (updated.size == stops.size && updated.map { it.id } == stops.map { it.id }) stops = updated
    }

    private fun setReached(index: Int, distance: Double = 0.0) {
        reached = index
        nextStopIndex = (index + 1).takeIf { it <= stops.lastIndex }
        closest = distance
        awaySince = -1
    }

    private fun timeOf(index: Int) = stops.getOrNull(index)?.let { parseTime(it.expectedDate ?: it.date) }?.toInstant()?.toEpochMilli()

    private fun located(stop: Station) = stop.latitude != 0.0 && stop.longitude != 0.0 && stop.latitude.isFinite() && stop.longitude.isFinite()

    /** Without a usable fix the timetable still moves the ride on, so call this while no fix arrives. */
    override fun tick(nowMillis: Long): JourneyAnnouncement? {
        if (arrived || reached < 0 || nowMillis - lastEvidence < SILENCE_MS) return null
        while (reached < stops.lastIndex - 1 && timeOf(reached + 1)?.let { nowMillis - it >= PASSED_MS } == true) setReached(reached + 1)
        val next = nextStopIndex ?: return null
        if (announcedNext == next || stops[next].canceled) return null
        return if (timeOf(reached)?.let { nowMillis - it >= LEFT_MS } == true) announceNext(next) else null
    }

    override fun update(fix: JourneyFix, nowMillis: Long): JourneyAnnouncement? {
        hasGoodFix = fix.ageMillis in 0..30_000 && fix.accuracy.isFinite() && fix.accuracy in 0f..60f &&
            fix.latitude.isFinite() && fix.longitude.isFinite() &&
            fix.latitude in -90.0..90.0 && fix.longitude in -180.0..180.0
        if (!hasGoodFix || arrived) {
            candidate = -1
            return tick(nowMillis)
        }
        // a network fix is good enough to board but too loose to say that a stop was passed or left
        val precise = fix.accuracy <= PRECISE_M
        if (precise) lastEvidence = nowMillis
        val distances = stops.map { s ->
            if (!located(s)) Double.POSITIVE_INFINITY else distance(fix.latitude, fix.longitude, s.latitude, s.longitude)
        }
        if (precise) {
            if (reached >= 0) passBy(fix, previous) else joinMidRoute(fix, nowMillis)
            previous = fix
            if (reached >= 0) closest = min(closest, distances[reached])
        }
        // a ride in progress moves on by passBy, here only the last stop is waited for (a route may run past a stop twice)
        val near = stops.indices.filter { i ->
            i >= reached && (reached < 0 || i == stops.lastIndex && i - reached <= 3) && !stops[i].canceled && distances[i] <= 70 &&
                (reached >= 0 || parseTime(stops[i].expectedDate ?: stops[i].date)?.let {
                    abs(it.toInstant().toEpochMilli() - nowMillis) <= 30 * 60_000
                } != false)
        }.minByOrNull { distances[it] }
        if (near != null && near != reached) {
            if (candidate != near) {
                candidate = near
                candidateSince = fix.elapsedMillis
            } else if (fix.elapsedMillis - candidateSince >= 3_000) {
                if (near == stops.lastIndex && (fix.speed == null || fix.speed > 3f)) return null
                setReached(near, distances[near])
                candidate = -1
                if (near == stops.lastIndex) {
                    arrived = true
                    return JourneyAnnouncement("arrived:$near", "Du bist an deiner Ausstiegshaltestelle ${spoken(stops[near])}. Bitte prüfe vor dem Aussteigen die Haltestelle.")
                }
            }
        } else if (near == null || near == reached) candidate = -1

        val next = nextStopIndex ?: return null
        if (announcedNext == next || reached < 0 || stops[next].canceled) return null
        if (!precise) return tick(nowMillis)
        // the bus announces the next stop right after leaving the last one. A moving bus is clearly away after a few
        // metres, standing still moves a noisy fix too, and a bus still driving in must not count as leaving
        val moving = fix.speed != null && fix.speed >= 2f
        val away = if (moving) max(LEAVE_M, 2.0 * fix.accuracy) else max(2.0 * LEAVE_M, 2.5 * fix.accuracy) * if (fix.speed != null && fix.speed < 1f) 2 else 1
        val d = distances[reached]
        if (d < away || d < closest + LEAVE_M / 2) { awaySince = -1; return null }
        // one noisy fix on the way in can look like leaving, a second one a moment later or a clear distance is proof
        if (awaySince < 0) awaySince = fix.elapsedMillis
        return if (fix.elapsedMillis - awaySince >= CONFIRM_MS || d >= 2 * away) announceNext(next) else null
    }

    // every stop the path from the last fix to this one went by, in order, so that a stop cannot be skipped between fixes
    private fun passBy(fix: JourneyFix, last: JourneyFix?) {
        val from = last ?: fix
        val gap = fix.elapsedMillis - from.elapsedMillis
        val reach = max(REACH_M, 1.5 * max(fix.accuracy, from.accuracy).toDouble())
        val nextReal = (reached + 1..stops.lastIndex).firstOrNull { !stops[it].canceled } ?: return
        // a gap in the fixes may hide several stops, but only as many as the bus could have driven past in that time
        // (a route that loops back can pass near a later stop)
        val budget = MAX_SPEED_MPS * gap / 1000.0 + reach
        var chain = 0.0
        var hit = -1
        var hitDistance = 0.0
        for (i in nextReal..min(reached + MAX_AHEAD, stops.lastIndex - 1)) {
            if (i > nextReal && located(stops[i]) && located(stops[i - 1]))
                chain += distance(stops[i - 1].latitude, stops[i - 1].longitude, stops[i].latitude, stops[i].longitude)
            if (chain > budget || !located(stops[i])) continue
            val d = segmentDistance(from, fix, stops[i])
            if (d <= reach) { hit = i; hitDistance = d }
        }
        if (hit >= 0) setReached(hit, hitDistance)
    }

    // starting the companion between two stops: moving on the line between two stops at the time the timetable expects it
    private fun joinMidRoute(fix: JourneyFix, nowMillis: Long) {
        val leg = (0 until stops.lastIndex).firstOrNull { i ->
            val a = timeOf(i)
            val b = timeOf(i + 1)
            a != null && b != null && nowMillis in a - JOIN_SLACK_MS..b + JOIN_SLACK_MS && located(stops[i]) && located(stops[i + 1]) &&
                (fix.speed ?: 0f) >= 4f && segmentDistance(fix, fix, stops[i], stops[i + 1]) <= JOIN_LATERAL_M
        }
        if (leg == null) { joinStop = -1; return }
        if (joinStop != leg) { joinStop = leg; joinSince = fix.elapsedMillis; return }
        if (fix.elapsedMillis - joinSince < 3_000) return
        setReached(leg)
        joinStop = -1
    }

    override fun confirmBusNextStop(next: Int, nowMillis: Long?): JourneyAnnouncement? {
        val current = nextStopIndex ?: return null
        if (arrived || next !in 1..stops.lastIndex || next < current || stops[next].canceled) return null
        setReached(maxOf(reached, next - 1))
        nowMillis?.let { lastEvidence = it }
        candidate = -1
        return if (announcedNext == next) null else announceNext(next)
    }

    private fun announceNext(next: Int): JourneyAnnouncement {
        announcedNext = next
        val text = "Nächster Halt: ${spoken(stops[next])}." +
            if (next == stops.lastIndex) " Hier steigst du aus. Bitte rechtzeitig den Halteknopf drücken." else ""
        return JourneyAnnouncement("next:$next", text)
    }

    companion object {
        private const val REACH_M = 45.0
        private const val LEAVE_M = 20.0
        private const val PRECISE_M = 30f
        private const val CONFIRM_MS = 1_000L
        private const val MAX_AHEAD = 4
        private const val MAX_SPEED_MPS = 30.0
        private const val SILENCE_MS = 20_000L
        private const val PASSED_MS = 60_000L
        private const val LEFT_MS = 30_000L
        private const val JOIN_SLACK_MS = 2 * 60_000L
        // the road bends between two stops, the straight line is only a guide
        private const val JOIN_LATERAL_M = 200.0

        fun spoken(stop: Station): String {
            val name = stop.name.orEmpty().replace(Regex("str\\.", RegexOption.IGNORE_CASE), "straße")
            val platform = stop.platform?.takeIf { it.isNotBlank() } ?: return name
            return "$name, " + if (platform.contains(Regex("Steig|Gleis|Bahnsteig", RegexOption.IGNORE_CASE))) platform else "Steig $platform"
        }

        /** "Soest, Bahnhof" is "Soest" on a train, "Sk-Scharmede" is read out in full, a track is "Gleis 2" ("G2" in the feeds). */
        fun spokenRail(stop: Station): String {
            val name = stop.name.orEmpty().trim()
                .replace(Regex(",\\s*(Bustreff\\s+)?(Bahnhof|Bf)\\s*$", RegexOption.IGNORE_CASE), "")
                .replace(Regex(",\\s*(Hauptbahnhof|Hbf)\\s*$", RegexOption.IGNORE_CASE), " Hauptbahnhof")
                .replace(Regex("\\bHbf\\b", RegexOption.IGNORE_CASE), "Hauptbahnhof")
                .replace(Regex("^Sk-"), "Salzkotten-").replace(Regex("^Pb-"), "Paderborn-")
            val platform = stop.platform?.trim()?.takeIf { it.isNotEmpty() } ?: return name
            val track = when {
                platform.contains(Regex("Gleis|Steig|Bahnsteig", RegexOption.IGNORE_CASE)) -> platform
                else -> "Gleis " + platform.replace(Regex("^G(?=\\d)", RegexOption.IGNORE_CASE), "")
            }
            return "$name, $track"
        }

        // metres from the stop to the straight path between two fixes (to a segment between two stops when [to] is given)
        private fun segmentDistance(a: JourneyFix, b: JourneyFix, stop: Station) =
            segmentDistance(a.latitude, a.longitude, b.latitude, b.longitude, stop.latitude, stop.longitude)

        private fun segmentDistance(a: JourneyFix, b: JourneyFix, from: Station, to: Station) =
            segmentDistance(from.latitude, from.longitude, to.latitude, to.longitude, a.latitude, a.longitude)

        private fun segmentDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double, lat: Double, lon: Double): Double {
            val k = cos(Math.toRadians(lat)) * 111_320.0
            val x2 = (lon2 - lon1) * k
            val y2 = (lat2 - lat1) * 110_574.0
            val px = (lon - lon1) * k
            val py = (lat - lat1) * 110_574.0
            val len2 = x2 * x2 + y2 * y2
            val t = if (len2 == 0.0) 0.0 else ((px * x2 + py * y2) / len2).coerceIn(0.0, 1.0)
            return hypot(px - t * x2, py - t * y2)
        }

        internal fun distance(a: Double, b: Double, c: Double, d: Double): Double {
            val lat = Math.toRadians(c - a)
            val lon = Math.toRadians(d - b)
            val h = sin(lat / 2).pow(2) + cos(Math.toRadians(a)) * cos(Math.toRadians(c)) * sin(lon / 2).pow(2)
            return 6_371_000 * 2 * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }
    }
}
