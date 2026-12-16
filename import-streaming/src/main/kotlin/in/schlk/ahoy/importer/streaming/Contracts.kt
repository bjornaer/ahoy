package `in`.schlk.ahoy.importer.streaming

import android.util.Log
import kotlinx.coroutines.flow.Flow
import java.io.File

enum class ProviderId { SPOTIFY, TIDAL, YOUTUBE, YOUTUBE_MUSIC, FILE }

sealed interface ProviderInput {
    data class Link(val url: String) : ProviderInput
    data class ExportFile(val file: File) : ProviderInput
    data object SignedIn : ProviderInput
}

data class RemotePlaylist(val remoteId: String, val name: String, val trackCount: Int?)

/** Reads a playlist's name and track list. Metadata only; audio goes through [AudioAcquirer]. */
interface PlaylistProvider {
    val id: ProviderId
    suspend fun listPlaylists(input: ProviderInput): List<RemotePlaylist>
    suspend fun readTracks(playlist: RemotePlaylist): Flow<RemoteTrack>
}

data class RemoteTrack(
    val title: String,
    val artists: List<String>,
    val album: String?,
    val durationMs: Long?,
    val isrc: String?,
    /** Stable provider identity used to resolve audio later; never an expiring stream URL. */
    val remoteId: String? = null,
    val pageUrl: String? = null,
)

/** What an [AudioAcquirer] hands back for one track. */
sealed interface Acquired {
    /** Audio saved in `.incoming/`; the library validates, names and moves it into `Songs/`. */
    data class Saved(val file: File) : Acquired
    /** Nothing was saved. [message] is shown on the missing entry. */
    data class Unavailable(val message: String) : Acquired
}

/**
 * The call Ahoy makes for a missing playlist entry: "get me this song as a file".
 * Implementations save into [incomingDir] only; the library owns `Songs/`.
 */
interface AudioAcquirer {
    val id: ProviderId
    suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired
}

/** Placeholder replaced by the device-paired librespot backend in the URL-import stage. */
class SpotifyAudioAcquirer : AudioAcquirer {
    override val id = ProviderId.SPOTIFY

    override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired {
        Log.i(TAG, "acquire: ${track.artists.joinToString()} - ${track.title} (isrc=${track.isrc}) -> placeholder, nothing fetched")
        return Acquired.Unavailable(PLACEHOLDER)
    }

    companion object {
        const val PLACEHOLDER = "Spotify download placeholder: not implemented in this build"
        private const val TAG = "SpotifyAudioAcquirer"
    }
}
