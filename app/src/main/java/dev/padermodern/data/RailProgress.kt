package dev.padermodern.data

import kotlin.math.*

/**
 * Follows a train ride. A train has few stops far apart and often no network between them, so the ride is kept on one
 * clock: the time of the timetable that the train is at right now. Without a position that clock runs on with the delay
 * last measured. A good fix reads it off the line, the timetable says when a train that keeps the plan is at that
 * point, and the gap to the wall clock is the delay. The next stop is announced half way, in time, between the
 * departure from the last stop and the arrival at the next one.
 */
class RailProgress private constructor(
    private var stops: List<Station>,
    val profile: VehicleProfile,
    private val track: RideTrack,
    private val timeline: RideTimeline,
) : RideTracker {
    override var nextStopIndex: Int? = null; private set
    override var arrived = false; private set
    override var hasGoodFix = false; private set

    /** Delay in ms: what the position showed last, until then what the live data said. */
    var delayMillis = 0L; private set
    var measured = false; private set

    override val note: String?
        get() {
            val minutes = (delayMillis / 60_000.0).roundToInt()
            return when {
                !measured || abs(delayMillis) < 90_000 -> null
                minutes > 0 -> "ca. $minutes min verspätet"
                else -> "ca. ${-minutes} min früher"
            }
        }

    private var joined = false
    private var reached = -1
    private var progress = 0L
    private var progressAt = 0L
    private var announcedNext = -1
    private var announcedAt = 0L
    private var reminded = false
    private var lastS: Double? = null
    private var lastSElapsed = 0L
    private var previous: JourneyFix? = null
    private var joinKey = Int.MIN_VALUE
    private var joinSince = 0L
    private var standSince = -1L
    private var lastEvidence = Long.MIN_VALUE / 2

    private val last get() = stops.lastIndex
    private fun ms(date: String?) = parseTime(date)?.toInstant()?.toEpochMilli()

    private fun liveDelay(now: Long): Long {
        var best = 0L
        var gap = Long.MAX_VALUE
        for (s in stops) {
            val planned = ms(s.date) ?: continue
            val expected = ms(s.expectedDate) ?: continue
            if (abs(planned - now) < gap) { gap = abs(planned - now); best = expected - planned }
        }
        return best
    }

    // the timetable time the train is at now
    private fun clock(now: Long) = if (joined) progress + (now - progressAt) else now - liveDelay(now)

    override fun refreshStops(updated: List<Station>) {
        if (updated.size == stops.size && updated.map { it.id } == stops.map { it.id }) stops = updated
    }

    private fun setProgress(value: Long, now: Long) {
        progress = value
        progressAt = now
        delayMillis = now - value
    }

    private fun advance(now: Long) {
        val t = clock(now)
        while (reached < last - 1 && timeline.arrival[reached + 1] <= t) reached++
        nextStopIndex = (reached + 1).takeIf { it <= last && reached >= 0 }
    }

    override fun tick(nowMillis: Long): JourneyAnnouncement? {
        if (arrived || !joined) return null
        // a ride that ended long ago and no position since: the companion must not keep running for hours
        if (nowMillis - lastEvidence > ABANDON_MS && clock(nowMillis) > timeline.arrival[last] + ABANDON_MS) {
            arrived = true
            nextStopIndex = null
            return null
        }
        advance(nowMillis)
        return announcement(nowMillis)
    }

    override fun update(fix: JourneyFix, nowMillis: Long): JourneyAnnouncement? {
        hasGoodFix = fix.ageMillis in 0..30_000 && fix.accuracy.isFinite() && fix.accuracy in 0f..60f &&
            fix.latitude.isFinite() && fix.longitude.isFinite() && fix.latitude in -90.0..90.0 && fix.longitude in -180.0..180.0
        if (!hasGoodFix || arrived) { standSince = -1; return tick(nowMillis) }
        // a network fix is good for boarding at most, it cannot tell where on the line a train is
        if (fix.accuracy > PRECISE_M) return tick(nowMillis)

        val before = previous
        previous = fix
        val speed = fix.speed ?: before?.let { derivedSpeed(it, fix) }
        arrival(fix, speed, nowMillis)?.let { return it }

        val hit = locate(fix)
        if (hit == null || hit.lateral > max(LATERAL_M, 3.0 * fix.accuracy)) { joinKey = Int.MIN_VALUE; return tick(nowMillis) }
        val s = hit.s
        val model = timeline.plannedAt(s)
        // a position far from where the timetable has the train is another line or a glitch
        if (joined && abs(model - clock(nowMillis)) > IMPLAUSIBLE_MS) return tick(nowMillis)
        lastS = s
        lastSElapsed = fix.elapsedMillis
        lastEvidence = nowMillis

        if (!joined) join(fix, s, speed, model, nowMillis) else follow(s, speed, model, nowMillis)
        if (!joined) return null
        advance(nowMillis)
        return announcement(nowMillis)
    }

    private fun derivedSpeed(a: JourneyFix, b: JourneyFix): Float? {
        val dt = (b.elapsedMillis - a.elapsedMillis) / 1000.0
        if (dt !in 0.5..10.0) return null
        return (JourneyProgress.distance(a.latitude, a.longitude, b.latitude, b.longitude) / dt).toFloat()
    }

    private fun locate(fix: JourneyFix): RideTrack.Hit? {
        val s = lastS
        if (joined && s != null) {
            val dt = ((fix.elapsedMillis - lastSElapsed) / 1000.0).coerceAtLeast(1.0)
            track.project(fix.latitude, fix.longitude, s - 300.0, s + profile.maxSpeed * dt + 300.0)
                ?.takeIf { it.lateral <= max(LATERAL_M, 3.0 * fix.accuracy) }?.let { return it }
        }
        return track.project(fix.latitude, fix.longitude)
    }

    // the stop whose station the position is in
    private fun zoneOf(s: Double): Int? =
        timeline.along.indices.minByOrNull { abs(timeline.along[it] - s) }?.takeIf { abs(timeline.along[it] - s) <= profile.stationZone }

    private fun join(fix: JourneyFix, s: Double, speed: Float?, model: Long, now: Long) {
        val guess = now - liveDelay(now)
        val k = zoneOf(s)
        val key: Int
        if (k != null && k < last && (speed ?: 0f) < 1.5f && guess in timeline.arrival[k] - JOIN_WINDOW_MS..timeline.departure[k] + JOIN_WINDOW_MS) {
            key = k
        } else if (speed != null && speed >= JOIN_SPEED && speed <= profile.maxSpeed && s < timeline.along[last] - profile.stationZone &&
            abs(model - guess) <= JOIN_DRIFT_MS) {
            key = -1
        } else {
            joinKey = Int.MIN_VALUE
            return
        }
        if (joinKey != key) { joinKey = key; joinSince = fix.elapsedMillis; return }
        if (fix.elapsedMillis - joinSince < JOIN_MS) return
        joined = true
        if (key >= 0) { reached = key; setProgress(min(guess, timeline.departure[key]), now); measured = guess > timeline.departure[key] }
        else { setProgress(model, now); measured = true }
    }

    private fun follow(s: Double, speed: Float?, model: Long, now: Long) {
        val clock = clock(now)
        val zone = zoneOf(s)
        val standing = speed != null && speed < 1.0f
        if (standing && zone != null) {
            // it waits in a station: it cannot have left before the timetable says, and if the time is up it is late
            val capped = min(clock, timeline.departure[zone])
            if (capped < clock) measured = true
            setProgress(capped, now)
            return
        }
        val gap = model - clock
        if (!timeline.sure(s)) {
            // stops without a position are put where the timetable says, which is off by kilometres: the delay measured at a
            // placed stop stays unless the position insists on a big change
            if (abs(gap) <= UNSURE_BAND_MS) return
            measured = true
            setProgress(clock + (UNSURE_SMOOTHING * (gap - sign(gap.toDouble()) * UNSURE_BAND_MS)).toLong(), now)
            return
        }
        measured = true
        // a standing train outside a station (a signal) is where the timetable had it at model time, however long ago
        setProgress(if (standing || abs(gap) > JUMP_MS) model else clock + (SMOOTHING * gap).toLong(), now)
    }

    private fun arrival(fix: JourneyFix, speed: Float?, now: Long): JourneyAnnouncement? {
        val stop = stops[last]
        val clock = if (joined) clock(now) else now - liveDelay(now)
        val near = if (stop.latitude != 0.0 && stop.longitude != 0.0)
            JourneyProgress.distance(fix.latitude, fix.longitude, stop.latitude, stop.longitude) <= profile.arriveDistance
        else false
        val standing = speed != null && speed <= 1.0f
        if (!near || !standing || stop.canceled || clock < timeline.arrival[last] - ARRIVAL_EARLY_MS || clock > timeline.arrival[last] + JOIN_WINDOW_MS) {
            standSince = -1
            return null
        }
        if (standSince < 0) { standSince = fix.elapsedMillis; return null }
        if (fix.elapsedMillis - standSince < ARRIVAL_MS) return null
        arrived = true
        reached = last
        nextStopIndex = null
        return JourneyAnnouncement("arrived:$last",
            "Du bist an deinem Ausstiegsbahnhof ${JourneyProgress.spokenRail(stop)}. Bitte prüfe vor dem Aussteigen den Bahnhof.")
    }

    private fun announcement(now: Long): JourneyAnnouncement? {
        val n = reached + 1
        if (n < 1 || n > last) return null
        val t = clock(now)
        val start = timeline.departure[reached]
        val hop = timeline.arrival[n] - start
        // half way in time, a hop too short for that is announced right after it began
        val due = if (hop < profile.shortHopSeconds * 1000L) start + SHORT_HOP_LAG_MS else start + hop / 2
        if (announcedNext != n) {
            if (t < due) return null
            announcedNext = n
            announcedAt = t
            reminded = false
            return if (stops[n].canceled) null else announceNext(n)
        }
        // the last stop gets a second call shortly before arrival when the half way one lies far back
        if (n == last && !reminded && !stops[n].canceled) {
            val remindAt = timeline.arrival[last] - profile.reminderSeconds * 1000L
            if (t >= remindAt && announcedAt < remindAt - REMINDER_GAP_MS) {
                reminded = true
                val minutes = ((timeline.arrival[last] - t) / 60_000.0).roundToInt().coerceAtLeast(1)
                val name = JourneyProgress.spokenRail(stops[last])
                return JourneyAnnouncement("soon:$last", if (minutes <= 1) "Gleich erreichst du $name. Hier steigst du aus."
                else "In etwa $minutes Minuten erreichst du $name. Hier steigst du aus.")
            }
        }
        return null
    }

    private fun announceNext(next: Int): JourneyAnnouncement {
        val name = JourneyProgress.spokenRail(stops[next])
        val text = "Nächster Halt: $name." + if (next == last) " Hier steigst du aus. Bitte mach dich rechtzeitig bereit." else ""
        return JourneyAnnouncement("next:$next", text)
    }

    override fun confirmBusNextStop(next: Int, nowMillis: Long?): JourneyAnnouncement? = null

    companion object {
        private const val PRECISE_M = 40f
        private const val LATERAL_M = 120.0
        private const val JOIN_MS = 3_000L
        private const val JOIN_SPEED = 6f
        private const val JOIN_WINDOW_MS = 30 * 60_000L
        private const val JOIN_DRIFT_MS = 12 * 60_000L
        private const val IMPLAUSIBLE_MS = 20 * 60_000L
        private const val JUMP_MS = 90_000L
        private const val SMOOTHING = 0.35
        private const val ABANDON_MS = 10 * 60_000L
        private const val UNSURE_BAND_MS = 240_000L
        private const val UNSURE_SMOOTHING = 0.1
        private const val ARRIVAL_MS = 4_000L
        private const val ARRIVAL_EARLY_MS = 150_000L
        private const val SHORT_HOP_LAG_MS = 10_000L
        private const val REMINDER_GAP_MS = 30_000L

        /** Null when the ride cannot be put on a line with times (then the stop by stop logic follows it). */
        fun create(stops: List<Station>, profile: VehicleProfile, encodedPath: String?): RailProgress? {
            if (stops.size < 2) return null
            val arrival = LongArray(stops.size)
            val departure = LongArray(stops.size)
            var floor = Long.MIN_VALUE
            for ((i, s) in stops.withIndex()) {
                val a = parseTime(s.date)?.toInstant()?.toEpochMilli() ?: return null
                val d = parseTime(s.departure)?.toInstant()?.toEpochMilli() ?: a
                arrival[i] = max(a, floor)
                departure[i] = max(d, arrival[i])
                floor = departure[i]
            }
            val points = encodedPath?.let { runCatching { decodePolyline(it) }.getOrNull() }.orEmpty()
            val track = RideTrack.of(points.ifEmpty { stops.map { it.latitude to it.longitude } }) ?: return null
            val (along, placed) = RideTimeline.alongOf(stops, arrival, departure, track, profile) ?: return null
            return RailProgress(stops, profile, track, RideTimeline(arrival, departure, along, profile.acceleration, placed))
        }
    }
}
