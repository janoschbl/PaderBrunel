package dev.padermodern.companion

import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.padermodern.MainActivity
import dev.padermodern.data.*
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*

/**
 * Runs the real foreground service on the device with a mock GPS that drives a train along the real track of a line
 * from Soest to Paderborn in real time. Arguments: line (RE11, RB89, 51), delay (s), placed (stops in between with
 * positions), blackout (no fix for 180 s in the middle of the second hop).
 */
class RailRideDeviceTest {
    private val tag = "RailRide"
    private val real = mapOf(
        "Bad Sassendorf, Bahnhof" to (51.58706 to 8.162317), "Lippstadt, Bustreff Bahnhof" to (51.671047 to 8.349535),
        "Dedinghausen, Bahnhof" to (51.67236 to 8.398281), "Ehringhausen, Bahnhof" to (51.662033 to 8.449527),
        "Geseke, Bahnhof" to (51.64523 to 8.510292), "Salzkotten, Bahnhof" to (51.672874 to 8.600489),
        "Sk-Scharmede, Bahnhof" to (51.71238 to 8.645719),
    )
    private fun ms(date: String?) = parseTime(date)!!.toInstant().toEpochMilli()

    @Test fun followsASimulatedTrain() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val line = args.getString("line", "RE11")
        val delay = args.getString("delay", "180").toDouble()
        val placed = args.getString("placed", "false") == "true"
        val blackout = args.getString("blackout", "true") == "true"

        val plan = Json { ignoreUnknownKeys = true; isLenient = true }.decodeFromString<BPlan>(
            inst.context.assets.open("plan-soest-paderborn.json").bufferedReader().readText())
        val route0 = BackendApi.toRoutes(plan, null).first { r -> r.partialRoutes.any { it.shortName == line } }
        val legIndex = route0.partialRoutes.indexOfFirst { it.shortName == line }
        // shift the plan so the train leaves 150 s from now
        val shift = System.currentTimeMillis() + 150_000 - ms(route0.partialRoutes[legIndex].stations.first().date)
        fun moved(d: String?) = d?.let { parseTime(it)!!.plusNanos(shift * 1_000_000).iso() }
        var leg = route0.partialRoutes[legIndex].let { l ->
            l.copy(stations = l.stations.map { s ->
                val withPos = if (placed) real[s.name]?.let { s.copy(latitude = it.first, longitude = it.second) } ?: s else s
                withPos.copy(date = moved(s.date), departure = moved(s.departure), expectedDate = moved(s.expectedDate))
            }, departureDate = moved(l.departureDate), arrivalDate = moved(l.arrivalDate))
        }
        val parts = route0.partialRoutes.toMutableList().also { it[legIndex] = leg }
        val route = route0.copy(partialRoutes = parts)

        // truth: the plan plus the delay, own acceleration, positions of the stops where they really are
        val track = RideTrack.of(decodePolyline(leg.encodedPath!!))!!
        val n = leg.stations.size
        val t0 = ms(leg.stations.first().date)
        val planArr = DoubleArray(n) { (ms(leg.stations[it].date) - t0) / 1000.0 }
        val planDep = DoubleArray(n) { (ms(leg.stations[it].departure ?: leg.stations[it].date) - t0) / 1000.0 }
        val along = DoubleArray(n) { i ->
            val s = leg.stations[i]
            val p = if (i == 0 || i == n - 1) s.latitude to s.longitude else real.getValue(s.name!!)
            track.project(p.first, p.second)!!.s
        }
        val depA = DoubleArray(n) { planDep[it] + delay }
        val arrA = DoubleArray(n) { planArr[it] + delay }
        val accel = 0.7
        fun sAt(t: Double): Double {
            if (t <= depA[0]) return along[0]
            for (i in 0 until n - 1) {
                if (t < arrA[i + 1]) {
                    if (t < depA[i]) return along[i]
                    val d = along[i + 1] - along[i]
                    val w = arrA[i + 1] - depA[i]
                    var lo = 0.0; var hi = d
                    repeat(40) { val m = (lo + hi) / 2; if (RideTimeline.hopSeconds(m, d, w, accel) < t - depA[i]) lo = m else hi = m }
                    return along[i] + lo
                }
            }
            return along.last()
        }
        val blackStart = depA[1.coerceAtMost(n - 2)] + (arrA[n - 1] - depA[1.coerceAtMost(n - 2)]) * 0.35
        val blackEnd = blackStart + 180

        val lm = ctx.getSystemService(LocationManager::class.java)
        runCatching { lm.removeTestProvider(LocationManager.GPS_PROVIDER) }
        lm.addTestProvider(LocationManager.GPS_PROVIDER, false, false, false, false, true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE)
        lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val announcements = mutableListOf<Pair<Double, String>>()
        val start = System.currentTimeMillis()
        try {
            scenario.onActivity { TripCompanion.start(it, "rail-sim-$line", route, legIndex) }
            val end = arrA[n - 1] + 150
            var last: String? = null
            val rnd = java.util.Random(7)
            while (true) {
                val t = (System.currentTimeMillis() - t0) / 1000.0
                if (t > end) break
                val onPlatform = t < depA[0] - 40
                val dark = blackout && t in blackStart..blackEnd
                if (!dark) {
                    val s = if (onPlatform) along[0] - 30 else sAt(t)
                    val (la, lo) = track.pointAt(s)
                    val speed = if (onPlatform) 0.0 else (sAt(t + 0.5) - sAt(t - 0.5)).coerceAtLeast(0.0)
                    val loc = Location(LocationManager.GPS_PROVIDER).apply {
                        latitude = la + rnd.nextGaussian() * 5 / 110_574.0
                        longitude = lo + rnd.nextGaussian() * 5 / 69_000.0
                        accuracy = 6f + rnd.nextInt(10)
                        this.speed = speed.toFloat()
                        time = System.currentTimeMillis()
                        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                    }
                    lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc)
                }
                val say = TripCompanion.state.value.lastAnnouncement
                if (say != null && say != last) {
                    last = say
                    announcements += t to say
                    Log.i(tag, "t=%.0f s  %s".format(t, say))
                }
                if (!TripCompanion.state.value.running && t > depA[0] + 60) break
                Thread.sleep(1000)
            }
        } finally {
            runCatching { lm.removeTestProvider(LocationManager.GPS_PROVIDER) }
            inst.runOnMainSync { TripCompanion.command(ctx, TripCompanion.STOP) }
            scenario.close()
        }
        // compare with the true half way point of every hop
        var worst = 0.0
        var found = 0
        for (k in 1 until n) {
            val name = JourneyProgress.spokenRail(leg.stations[k])
            val hit = announcements.firstOrNull { it.second.startsWith("Nächster Halt: $name.") } ?: continue
            found++
            val mid = (depA[k - 1] + arrA[k]) / 2
            val err = hit.first - mid
            worst = max(worst, abs(err))
            Log.i(tag, "stop %d %s announced %+.0f s from the true half way point (%.0f s before arrival)".format(k, name, err, arrA[k] - hit.first))
        }
        val arrived = announcements.any { it.second.startsWith("Du bist an deinem Ausstiegsbahnhof") }
        Log.i(tag, "RESULT line=$line delay=$delay placed=$placed blackout=$blackout announced=$found/${n - 1} worst=%.0f s arrived=$arrived".format(worst))
        assertTrue("every stop announced ($found of ${n - 1})", found == n - 1)
        assertTrue("arrival announced", arrived)
        assertTrue("worst error ${worst} s", worst <= if (placed) 45 else 100)
    }
}
