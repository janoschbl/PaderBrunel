package dev.padermodern.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** The app's list against the backend's answer for the real search that showed one bus per hour. */
class RankingCoverageTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val berlin = ZoneId.of("Europe/Berlin")

    private fun rows(file: String, at: Long, variety: Boolean = true): List<Route> {
        val plan = json.decodeFromString<BPlan>(javaClass.getResource(file)!!.readText())
        val routes = BackendApi.toRoutes(plan, null, "Marsenweg", "Geseke Bahnhof")
        val window = TripSearch.window(Instant.ofEpochSecond(at).atZone(berlin), false)
        return TripSearch.rank(routes, window, TripPrefs(minTransferMin = 3, maxChanges = 2, variety = variety))
    }

    private fun show(r: Route) = "${r.departureDate!!.substring(11, 16)}-${r.arrivalDate!!.substring(11, 16)} " + r.rides.joinToString(">") { it.shortName ?: "?" }

    @Test fun printKoeln() {
        val plan = json.decodeFromString<BPlan>(javaClass.getResource("/backend-plan-koeln-dense.json")!!.readText())
        val routes = BackendApi.toRoutes(plan, null, "Ebertplatz", "Mülheim")
        val window = TripSearch.window(Instant.ofEpochSecond(1796126400).atZone(berlin), false)
        val shown = TripSearch.rank(routes, window, TripPrefs(minTransferMin = 3, maxChanges = 2, variety = true))
        val inWindow = routes.count { parseTime(it.departureDate)!! in window.from..window.to }
        println("KOELN offered=${routes.size} inWindow=$inWindow shown=${shown.size}\n" + shown.joinToString("\n") { show(it) })
        // the backend now covers the whole three hours; with 12 itineraries the old answer ended 40 minutes in
        assertTrue("$inWindow connections in the window", inWindow >= 40)
        assertTrue(shown.size >= 4)
        // every shown row is a connection of the backend, none is made up by the ranking
        assertTrue(shown.all { s -> routes.any { it.key == s.key } })
    }

    @Test fun printMarsenwegGeseke() {
        val shown = rows("/backend-plan-marsenweg-geseke.json", 1796148000)
        println("SHOWN:\n" + shown.joinToString("\n") { show(it) })
        // every train is offered with at least two ways to reach it (the backend sends up to four)
        val perTrain = shown.groupBy { r -> r.rides.last().departureDate }
        assertTrue("ways per train: " + perTrain.mapValues { it.value.size }, perTrain.values.count { it.size >= 2 } >= 2)
    }
}
