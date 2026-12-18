package `in`.schlk.ahoy.importer.streaming

import android.util.Log
import `in`.schlk.ahoy.library.Match
import `in`.schlk.ahoy.library.Song
import `in`.schlk.ahoy.library.WantedTrack
import `in`.schlk.ahoy.library.jaroWinkler
import `in`.schlk.ahoy.library.matchTrack
import `in`.schlk.ahoy.library.normalise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Matching YouTube results tried per Spotify track before giving up. */
private const val MAX_CANDIDATES = 3

/** Spotify metadata only: find a confident YouTube match and reuse its M4A downloader. */
class SpotifyAudioAcquirer(
    private val searchProvider: YouTubePlaylistProvider,
    private val downloader: YouTubeAudioAcquirer,
) : AudioAcquirer {
    override val id = ProviderId.SPOTIFY

    override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired = withContext(Dispatchers.IO) {
        try {
            val query = "${track.artists.joinToString(" ")} ${track.title}".trim()
            val candidates = searchProvider.search(query, 5)
            if (candidates.isEmpty()) return@withContext Acquired.Unavailable("No YouTube results for this Spotify track")
            val wanted = WantedTrack(track.title, track.artists.joinToString(", "), track.album, track.durationMs, track.isrc)
            val songs = candidates.map { candidate ->
                candidate.copy(artists = candidate.artists.map(::cleanYouTubeChannel)).asSong()
            }
            val match = matchTrack(wanted, songs)
            val first = candidates.first()
            Log.e("SpotifyMatch", "status=${match.status}, titleScore=${jaroWinkler(normalise(track.title).text, normalise(first.title).text)}, artistScore=${jaroWinkler(normalise(track.artists.joinToString(", ")).text, normalise(cleanYouTubeChannel(first.artists.joinToString(", "))).text)}, wantMs=${track.durationMs}, candidateMs=${first.durationMs}")
            // If the best match can't be downloaded, the next one that still matches gets a turn.
            var remaining = songs
            var next = match
            var failure: Acquired.Unavailable? = null
            repeat(MAX_CANDIDATES) {
                val song = next.song
                if (next.status == Match.Status.MISSING || song == null) {
                    return@withContext failure ?: Acquired.Unavailable("No close YouTube match for this Spotify track")
                }
                when (val result = downloader.acquire(candidates.first { it.remoteId == song.id }, incomingDir)) {
                    is Acquired.Saved -> return@withContext result
                    is Acquired.Unavailable -> {
                        if (result.botCheck) return@withContext result // every other candidate would get the same answer
                        failure = result
                    }
                }
                remaining = remaining.filter { it.id != song.id }
                next = matchTrack(wanted, remaining)
            }
            failure ?: Acquired.Unavailable("No close YouTube match for this Spotify track")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Acquired.Unavailable(e.message ?: "No close YouTube match for this Spotify track")
        }
    }
}

internal fun cleanYouTubeChannel(raw: String): String = raw
    .replace(Regex("""\s+-\s+Topic$""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("""VEVO$""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("""\s+Official( Channel)?$""", RegexOption.IGNORE_CASE), "")
    .trim()

private fun RemoteTrack.asSong() = Song(
    id = remoteId.orEmpty(),
    fileName = remoteId.orEmpty(),
    size = 0,
    mtime = 0,
    sha256 = remoteId.orEmpty(),
    title = title,
    artist = artists.joinToString(", "),
    album = album.orEmpty(),
    durationMs = durationMs ?: 0,
    isrc = isrc,
    format = "m4a",
    addedAt = 0,
)
