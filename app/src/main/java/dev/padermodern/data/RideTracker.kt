package dev.padermodern.data

/** What the trip companion needs from the logic that follows one ride, so a bus and a train can differ behind it. */
interface RideTracker {
    val nextStopIndex: Int?
    val arrived: Boolean
    val hasGoodFix: Boolean

    /** A short remark for the status line, e.g. the delay measured on the way. */
    val note: String? get() = null

    /** A fix arrived. [nowMillis] is the wall clock, the timetable is read against it. */
    fun update(fix: JourneyFix, nowMillis: Long): JourneyAnnouncement?

    /** No usable fix: the timetable alone moves the ride on. */
    fun tick(nowMillis: Long): JourneyAnnouncement?

    fun refreshStops(updated: List<Station>)

    fun confirmBusNextStop(next: Int, nowMillis: Long? = null): JourneyAnnouncement?

    companion object {
        /** Trains follow the timetable with a delay measured on the way, everything else keeps the stop by stop logic. */
        fun forLeg(leg: PartialRoute): RideTracker {
            val profile = VehicleProfile.of(leg)
            return profile?.let { RailProgress.create(leg.stations, it, leg.encodedPath) } ?: JourneyProgress(leg.stations)
        }
    }
}
