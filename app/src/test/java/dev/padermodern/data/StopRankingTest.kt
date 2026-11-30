package dev.padermodern.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real EFA answers (recorded 2026-11-30): the hit list comes in no useful order. */
class StopRankingTest {
    private fun hits(name: String) = EfaApi.parseLocations(javaClass.getResource("/efa-stopfinder-$name.json")!!.readText())
    private val paderborn = SearchContext(known = listOf(
        Station(type = "stop", id = "23207000", name = "Hauptbahnhof", locality = "Paderborn", latitude = 51.71298, longitude = 8.74050),
        Station(type = "street", name = "Paderborn, Marsenweg", locality = "Paderborn", latitude = 51.72777, longitude = 8.76695),
    ))

    @Test fun townNameFindsItsRailwayStationFirst() {
        val raw = hits("geseke")
        assertEquals("Bahnhof", raw.last().name) // the bug: listed last
        val ranked = StopRanking.rank("geseke", raw)
        assertEquals("Geseke", ranked.first().locality)
        assertEquals("Bahnhof", ranked.first().name)
        // other stops of the town before stops that merely contain the word
        val towns = ranked.map { it.locality }
        assertTrue(towns.indexOf("Geseke") < towns.indexOf("Altengeseke"))
        assertTrue(towns.indexOf("Geseke") < towns.indexOf("Neuengeseke"))
    }

    @Test fun townNameWinsWhateverTheRegion() {
        // a traveller from the far north east still gets Geseke Bahnhof first
        val far = SearchContext(known = listOf(Station(type = "stop", id = "1", name = "Hbf", locality = "Hamburg", latitude = 53.55, longitude = 10.0)))
        assertEquals("Bahnhof", StopRanking.rank("geseke", hits("geseke"), far).first().name)
    }

    @Test fun ownTownStreetBeatsSameNameFarAway() {
        val raw = hits("marsenweg")
        val index = raw.indexOfFirst { it.locality == "Paderborn" }
        assertTrue("Paderborn hit is in the raw list, deep down", index > 5)
        val ranked = StopRanking.rank("marsenweg", raw, paderborn)
        assertEquals("Paderborn", ranked.first().locality)
        // without a region the exact name still beats near misses ("Schlaugenweg")
        val plain = StopRanking.rank("marsenweg", raw)
        assertTrue(plain.take(2).all { it.name.orEmpty().contains("Marsenweg") })
    }

    @Test fun placesUsedBeforeAnswerOffline() {
        val found = StopRanking.offline("hauptb", paderborn, onlyStops = false)
        assertEquals(listOf("Hauptbahnhof"), found.map { it.name })
        assertTrue(StopRanking.offline("hauptb", paderborn, onlyStops = false).isNotEmpty())
        assertTrue(StopRanking.offline("zzz", paderborn, onlyStops = false).isEmpty())
        // a street is no stop where only stops are wanted
        assertTrue(StopRanking.offline("marsen", paderborn, onlyStops = true).isEmpty())
    }

    @Test fun mergeKeepsOneEntryPerPlace() {
        val a = Station(type = "stop", id = "24032585", globalId = "de:05974:32585", name = "Bahnhof", locality = "Geseke", latitude = 51.64523, longitude = 8.51029)
        val b = a.copy(id = "de:05974:32585", globalId = null, name = "Geseke Bahnhof")
        assertEquals(1, StopRanking.distinct(listOf(a, b.copy(globalId = "de:05974:32585"))).size)
    }

    @Test fun regionTownWidensTheSearch() = runBlocking {
        val asked = mutableListOf<String>()
        val result = StopSearch.search("marsenweg", false, paderborn) { q, _ ->
            asked += q
            if (q == "marsenweg") hits("marsenweg").filter { it.locality != "Paderborn" } else hits("marsenweg").filter { it.locality == "Paderborn" }
        }
        assertEquals(setOf("marsenweg", "marsenweg Paderborn", "marsenweg hbf"), asked.toSet())
        assertEquals("Paderborn", result.first().locality)
    }

    @Test fun networkFailureStillShowsKnownPlaces() = runBlocking {
        val result = StopSearch.search("hauptb", false, paderborn) { _, _ -> error("offline") }
        assertEquals("Hauptbahnhof", result.single().name)
    }

    @Test fun wordsFoldUmlautsAndStreetSuffix() {
        assertEquals(listOf("geseker", "strasse"), StopRanking.words("Geseker Str."))
        assertEquals(listOf("geseker", "strasse"), StopRanking.words("Geseker Straße"))
    }
}

/** 40 towns across NRW and beyond, recorded from the EFA: a town name must lead to the town's main station. */
class StopRankingTownsTest {
    private val towns = kotlinx.serialization.json.Json.parseToJsonElement(javaClass.getResource("/efa-stopfinder-towns.json")!!.readText())
        .let { it as kotlinx.serialization.json.JsonObject }

    private fun hub(s: Station) = s.isStop && Regex("bahnhof|hbf|zob|\\bbf\\b", RegexOption.IGNORE_CASE).containsMatchIn(s.name.orEmpty())

    @Test fun townNameLeadsToItsMainStation() {
        var rawTop = 0; var rankedTop = 0; var cases = 0
        val misses = mutableListOf<String>()
        for ((town, body) in towns) {
            val raw = EfaApi.parseLocations(body.toString())
            val hubs = raw.filter { hub(it) && it.locality.orEmpty().startsWith(town, true) }
            if (hubs.isEmpty()) continue
            cases++
            val ranked = StopRanking.rank(town.lowercase(), raw)
            // any station of the town's own, named Bahnhof/Hbf/ZOB, counts as the main station
            if (hubs.any { it.key == raw.first().key }) rawTop++
            if (ranked.first().let { hub(it) && it.locality.orEmpty().startsWith(town, true) }) rankedTop++ else misses += "$town -> ${ranked.first().let { qualified(it) }}"
        }
        println("town search: $cases towns with a station in the hits, raw order top-1 $rawTop, ranked top-1 $rankedTop; misses $misses")
        assertTrue("ranked $rankedTop of $cases", rankedTop >= cases * 0.9)
        assertTrue(rankedTop > rawTop)
    }

    private fun qualified(s: Station) = StopRanking.qualified(s)
}

class StopSearchRobustnessTest {
    @Test fun umlautsMatchBothSpellings() {
        val koeln = Station(type = "stop", id = "1", name = "Hbf", locality = "Köln", latitude = 50.94, longitude = 6.96)
        assertTrue(StopRanking.textScore(StopRanking.words("koeln"), koeln) > 0)
        assertTrue(StopRanking.textScore(StopRanking.words("koln"), koeln) > 0)
        assertTrue(StopRanking.textScore(StopRanking.words("köln"), koeln) > 0)
    }

    @Test fun punctuationOnlyQueryAsksNothing() = kotlinx.coroutines.runBlocking {
        val asked = mutableListOf<String>()
        val r = StopSearch.search("!!", false, SearchContext()) { q, _ -> asked += q; emptyList() }
        assertTrue(r.isEmpty() && asked.isEmpty())
    }

    @Test fun sameCoordinatesAreOneRow() {
        val a = Station(type = "address", name = "Weg 1", latitude = 51.0, longitude = 8.0)
        val b = Station(type = "address", name = "Weg 1 b", latitude = 51.0, longitude = 8.0)
        assertTrue(StopRanking.distinct(listOf(a, b)).size == 1)
    }

    @Test fun fastProbeSurvivesStalledOne() = kotlinx.coroutines.runBlocking {
        val ctx = SearchContext(known = listOf(Station(type = "stop", id = "9", name = "Hbf", locality = "Paderborn", latitude = 51.7, longitude = 8.7)))
        val hbf = Station(type = "stop", id = "24012345", globalId = "de:05915:12345", name = "Hbf", locality = "Hamm (Westf)", latitude = 51.68, longitude = 7.81)
        val r = StopSearch.search("hamm", false, ctx) { q, _ ->
            when (q) { "hamm" -> emptyList(); "hamm Paderborn" -> { kotlinx.coroutines.delay(60_000); emptyList() }; else -> listOf(hbf) }
        }
        assertTrue(r.any { it.id == "24012345" })
    }
}
