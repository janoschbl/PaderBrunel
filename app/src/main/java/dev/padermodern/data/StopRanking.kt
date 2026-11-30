package dev.padermodern.data

import kotlin.math.cos
import kotlin.math.hypot

/** What the ranking knows about the traveller: places used before (newest first) and favorites. */
data class SearchContext(
    val known: List<Station> = emptyList(),
    val favorites: List<Station> = emptyList(),
) {
    /** Centre of the places used lately; the stops of a region the traveller is active in rank first. */
    val anchor: Pair<Double, Double>? by lazy {
        val near = (known.take(6) + favorites.take(2)).filter { it.latitude != 0.0 || it.longitude != 0.0 }
        if (near.isEmpty()) null else near.map { it.latitude }.sorted()[near.size / 2] to near.map { it.longitude }.sorted()[near.size / 2]
    }

    /** Town names of the most recent places, used to widen a search ("marsenweg" also asks "marsenweg paderborn"). */
    val localities: List<String> by lazy {
        known.take(6).mapNotNull { it.locality?.takeIf { l -> l.isNotBlank() } ?: it.name?.substringBefore(',')?.takeIf { l -> l.isNotBlank() && it.name!!.contains(",") } }
            .distinct().take(2)
    }
}

/**
 * Orders stop and address hits. The EFA answers with up to 30 hits in no useful order ("Geseke" lists the railway
 * station last, "Marsenweg" the street of the traveller's own town 16th). A hit scores by how well its words match
 * the query (whole word, word start, inside a word), a bonus for hubs, for places used before and for nearness to
 * the traveller's region.
 */
object StopRanking {
    private const val EXACT = 3
    private const val PREFIX = 2
    private const val INSIDE = 1

    fun fold(s: String): String =
        s.lowercase().replace("ß", "ss").replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
            .replace(Regex("str\\b\\.?"), "strasse")

    private fun plainVowels(w: String) = w.replace("ae", "a").replace("oe", "o").replace("ue", "u")

    fun words(s: String): List<String> = fold(s).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    /** "Geseke, Bahnhof": the town in front unless the name already carries it. */
    fun qualified(s: Station): String {
        val n = s.name.orEmpty()
        val l = s.locality
        return if (l.isNullOrBlank() || n.startsWith(l) || n.contains(",")) n else "$l, $n"
    }

    private fun isHub(s: Station): Boolean =
        s.isStop && Regex("\\b(bahnhof|hauptbahnhof|hbf|zob|busbahnhof|bf)\\b", RegexOption.IGNORE_CASE).containsMatchIn(s.name.orEmpty())

    /** 0 when a query word is missing from the hit altogether, else 1..100. */
    fun textScore(query: List<String>, s: Station): Int {
        if (query.isEmpty()) return 0
        // "Hbf" and "Hauptbahnhof" are one word
        val own = words(s.name.orEmpty())
        // the town counts as a word of the hit even when the name already holds a comma ("RW-Rheda, Bahnhof")
        // "Köln" is typed "koeln" or "koln": the hit carries both spellings
        val hit = (words(s.locality.orEmpty()).filter { it !in own } + own).flatMap {
            listOfNotNull(it, if (it == "hauptbahnhof") "hbf" else null, plainVowels(it).takeIf { p -> p != it })
        }
        if (hit.isEmpty()) return 0
        var sum = 0
        for (q in query) {
            val best = hit.maxOf { w ->
                when {
                    w == q -> EXACT
                    w.startsWith(q) -> PREFIX
                    q.length >= 3 && w.contains(q) -> INSIDE
                    else -> 0
                }
            }
            if (best == 0) return 0
            sum += best
        }
        var score = sum * 100 / (EXACT * query.size)
        // the name as typed ("Marsenweg" for "Paderborn, Marsenweg") beats a longer name that merely contains it
        if (own == query) score += 12 else if (hit.size > query.size) score -= (hit.size - query.size).coerceAtMost(8)
        return score
    }

    private fun meters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dy = (aLat - bLat) * 111_320.0
        val dx = (aLon - bLon) * 111_320.0 * cos(Math.toRadians((aLat + bLat) / 2))
        return hypot(dx, dy)
    }

    private fun nearness(s: Station, anchor: Pair<Double, Double>?): Int {
        if (anchor == null || (s.latitude == 0.0 && s.longitude == 0.0)) return 0
        val km = meters(s.latitude, s.longitude, anchor.first, anchor.second) / 1000
        return when { km <= 10 -> 24; km <= 30 -> 16; km <= 80 -> 9; km <= 200 -> 3; else -> 0 }
    }

    private fun sameSpot(a: Station, b: Station): Boolean {
        if (a.key == b.key) return true
        val ga = BackendApi.globalId(a); val gb = BackendApi.globalId(b)
        if (ga != null && gb != null) return ga == gb
        if (a.id != null && a.id == b.id) return true
        if (a.type != b.type && !(a.isStop && b.isStop)) return false
        if (fold(qualified(a)) != fold(qualified(b))) return false
        val bothPlaced = (a.latitude != 0.0 || a.longitude != 0.0) && (b.latitude != 0.0 || b.longitude != 0.0)
        return !bothPlaced || meters(a.latitude, a.longitude, b.latitude, b.longitude) < 150
    }

    fun distinct(list: List<Station>): List<Station> {
        val out = ArrayList<Station>()
        for (s in list) if (out.none { sameSpot(it, s) }) out += s
        return out
    }

    fun rank(query: String, found: List<Station>, ctx: SearchContext = SearchContext(), limit: Int = 30): List<Station> {
        val q = words(query)
        val anchor = ctx.anchor
        val scored = distinct(found).mapIndexed { i, s ->
            val text = textScore(q, s)
            val used = ctx.favorites.indexOfFirst { sameSpot(it, s) }.let { if (it >= 0) 30 else 0 } +
                ctx.known.indexOfFirst { sameSpot(it, s) }.let { if (it < 0) 0 else (24 - it).coerceAtLeast(8) }
            // a place used before is worth little when the words do not fit at all
            val total: Double = if (text == 0) 0.5 * (nearness(s, anchor) + used)
                else (text + used + nearness(s, anchor) + (if (isHub(s)) 10 else 0) + (if (s.isStop) 4 else 0)).toDouble()
            Triple(s, total, i)
        }
        return scored.sortedWith(compareByDescending<Triple<Station, Double, Int>> { it.second }.thenBy { it.third })
            .map { it.first }.take(limit)
    }

    /** Places used before that fit [query]; answered without network, so they show while typing. */
    fun offline(query: String, ctx: SearchContext, onlyStops: Boolean, limit: Int = 8): List<Station> {
        val q = words(query)
        if (q.isEmpty()) return emptyList()
        val pool = distinct(ctx.favorites + ctx.known).filter { (!onlyStops || it.isStop) && textScore(q, it) > 0 }
        return rank(query, pool, ctx, limit)
    }

    /** Merges more hits behind [first], ranked as one list. */
    fun merge(query: String, ctx: SearchContext, vararg lists: List<Station>, limit: Int = 30): List<Station> =
        rank(query, lists.flatMap { it }, ctx, limit)
}
