package `in`.schlk.ahoy.importer.free

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope

private data class SearchOutcome(
    val source: FreeMusicSource,
    val tracks: List<FreeTrack>?,
    val error: Exception?,
)

/** One source can fail without cancelling or hiding the other's results (F4). */
suspend fun searchFreeMusic(sources: List<FreeMusicSource>, query: String, page: Int): CombinedSearch = supervisorScope {
    val calls = sources.map { source ->
        async {
            try {
                SearchOutcome(source, source.search(query, page), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SearchOutcome(source, null, e)
            }
        }
    }
    val tracks = mutableListOf<FreeTrack>()
    val errors = mutableMapOf<SourceId, String>()
    calls.forEach { call ->
        val result = call.await()
        result.tracks?.let(tracks::addAll)
        result.error?.let { errors[result.source.id] = it.message ?: it.javaClass.simpleName }
    }
    CombinedSearch(tracks, errors)
}
