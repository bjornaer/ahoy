package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.flow.Flow
import java.io.File

enum class ProviderId { SPOTIFY, TIDAL, YOUTUBE, YOUTUBE_MUSIC, FILE }

sealed interface ProviderInput {
    data class Link(val url: String) : ProviderInput
    data class ExportFile(val file: File) : ProviderInput
    data object SignedIn : ProviderInput
}

/** [totalTracks]: the playlist's real length when the provider could read only [trackCount] of it. */
data class RemotePlaylist(val remoteId: String, val name: String, val trackCount: Int?, val totalTracks: Int? = null)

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

/** The stable part of yt-dlp's bot-check error. */
const val BOT_CHECK = "not a bot"

/** What an [AudioAcquirer] hands back for one track. */
sealed interface Acquired {
    /** Audio saved in `.incoming/`; the library validates, names and moves it into `Songs/`. */
    data class Saved(val file: File) : Acquired
    /** Nothing was saved. [message] is shown on the missing entry. */
    data class Unavailable(val message: String) : Acquired {
        /** YouTube's "Sign in to confirm you're not a bot": it's about this network, not this video, and passes with time. */
        val botCheck get() = BOT_CHECK in message
    }
}

/**
 * The call Ahoy makes for a missing playlist entry: "get me this song as a file".
 * Implementations save into [incomingDir] only; the library owns `Songs/`.
 */
interface AudioAcquirer {
    val id: ProviderId
    suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired
}
