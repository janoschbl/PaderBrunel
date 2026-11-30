package dev.padermodern.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One search box: the places used before answer at once, the EFA and the provider answer for the typed words and,
 * when the traveller has a home region, once more for the words plus its town, and for one word also for "word hbf" ("marsenweg" also asks "marsenweg
 * paderborn"). Everything is ranked as one list.
 */
object StopSearch {
    /** The widened searches only add hits, so they never hold up the plain one for long. */
    private const val EXTRA_WAIT_MILLIS = 1_500L

    suspend fun search(
        query: String,
        onlyStops: Boolean,
        ctx: SearchContext,
        lookup: suspend (String, Boolean) -> List<Station> = { q, only -> SrsApi.searchStations(q, only) },
    ): List<Station> = coroutineScope {
        if (StopRanking.words(query).isEmpty()) return@coroutineScope emptyList()
        val typed = StopRanking.fold(query)
        val hints = ctx.localities.filter { StopRanking.fold(it) !in typed }
        val own = StopRanking.offline(query, ctx, onlyStops)
        val plain = async { runCatching { lookup(query.trim(), onlyStops) } }
        // The EFA stops at 30 hits: "hamm" lists suburbs and streets but not Hamm Hbf. One more search for the town's
        // main station fills that gap.
        val probes = if (StopRanking.words(query).size == 1 && query.trim().length >= 3) listOf("${query.trim()} hbf") else emptyList()
        val extras = (hints.map { "${query.trim()} $it" } + probes).map { q -> async { runCatching { lookup(q, onlyStops) }.getOrNull() } }
        val first = plain.await()
        first.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        // each probe keeps its answer when it arrives before the shared deadline; only the pending ones are dropped
        val more = withTimeoutOrNull(EXTRA_WAIT_MILLIS) { extras.map { async { it.await() } }.awaitAll().filterNotNull() }
            ?: extras.filter { it.isCompleted && !it.isCancelled }.mapNotNull { it.getCompleted() }
        val net = first.getOrNull().orEmpty()
        if (first.isFailure && net.isEmpty() && more.isEmpty() && own.isEmpty()) throw first.exceptionOrNull()!!
        extras.forEach { it.cancel() }
        StopRanking.merge(query, ctx, own, net, *more.toTypedArray())
    }
}
