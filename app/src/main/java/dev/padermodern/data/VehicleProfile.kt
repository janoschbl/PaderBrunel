package dev.padermodern.data

/**
 * What a kind of train does differently from a bus. The numbers are typical values of the vehicle class, not
 * measurements of one line: top speed (m/s), acceleration and braking (m/s²), how far from its stop point a train still
 * counts as being in the station (platforms are long and the stop point sits at the building), how far it must have
 * driven off to count as departed, and the radius within which a standing train has arrived.
 */
data class VehicleProfile(
    val kind: Kind,
    val maxSpeed: Double,
    val acceleration: Double,
    val stationZone: Double,
    val leaveDistance: Double,
    val arriveDistance: Double,
    /** A hop shorter than this is announced right after departure, there is no time for a half way point. */
    val shortHopSeconds: Int,
    /** Reminder before the last stop when the ride is long enough for the half way announcement to be far away. */
    val reminderSeconds: Int,
) {
    enum class Kind(val label: String) { Ice("ICE"), InterCity("IC"), Express("RE"), Regional("RB"), SBahn("S-Bahn") }

    companion object {
        val ICE = VehicleProfile(Kind.Ice, 83.0, 0.5, 350.0, 200.0, 250.0, 150, 300)
        val INTERCITY = VehicleProfile(Kind.InterCity, 55.0, 0.5, 300.0, 180.0, 220.0, 150, 240)
        val EXPRESS = VehicleProfile(Kind.Express, 50.0, 0.8, 250.0, 150.0, 200.0, 150, 180)
        val REGIONAL = VehicleProfile(Kind.Regional, 45.0, 0.9, 200.0, 120.0, 150.0, 120, 120)
        val SBAHN = VehicleProfile(Kind.SBahn, 40.0, 1.0, 180.0, 100.0, 150.0, 100, 90)

        private val longDistance = Regex("^(ICE|IC|EC|ECE|RJX?|NJ|FLX|TGV|THA)\\b", RegexOption.IGNORE_CASE)
        private val express = Regex("^((RE|MEX|IRE|HLB|RS)\\s*\\d+|RRX)", RegexOption.IGNORE_CASE)
        private val suburban = Regex("^S\\s*\\d+", RegexOption.IGNORE_CASE)

        /** The profile of a rail ride, null for buses, trams and everything else that keeps the bus logic. */
        fun of(leg: PartialRoute): VehicleProfile? {
            if (leg.isWalk) return null
            val name = (leg.shortName ?: leg.lineName).orEmpty().trim()
            return when (leg.product) {
                "HIGHSPEED_RAIL" -> ICE
                "LONG_DISTANCE", "NIGHT_RAIL" -> if (name.startsWith("ICE", true)) ICE else INTERCITY
                "REGIONAL_FAST_RAIL" -> EXPRESS
                "REGIONAL_RAIL", "RAIL", "OTHER_RAIL" -> byName(name) ?: REGIONAL
                "SUBURBAN" -> SBAHN
                null -> fromLegacy(leg, name)
                else -> null
            }
        }

        private fun byName(name: String) = when {
            longDistance.containsMatchIn(name) -> if (name.startsWith("ICE", true) || name.startsWith("TGV", true)) ICE else INTERCITY
            express.containsMatchIn(name) -> EXPRESS
            suburban.containsMatchIn(name) -> SBAHN
            name.startsWith("RB", true) -> REGIONAL
            else -> null
        }

        // sources without a vehicle class: the badge and the type decide, a regional bus (R50, T4) is not a train
        private fun fromLegacy(leg: PartialRoute, name: String): VehicleProfile? {
            if (leg.trainLabel.equals("ICE", true)) return ICE
            val rail = leg.type == 6 || leg.vehicleRideType == "TRAIN" || leg.typeName.equals("Zug", true) || leg.typeName.equals("S-Bahn", true) ||
                longDistance.containsMatchIn(name) || Regex("^(RE|RB|RRX|MEX)\\s*\\d+", RegexOption.IGNORE_CASE).containsMatchIn(name)
            if (!rail) return null
            return byName(name) ?: if (leg.typeName.equals("S-Bahn", true)) SBAHN else REGIONAL
        }
    }
}
