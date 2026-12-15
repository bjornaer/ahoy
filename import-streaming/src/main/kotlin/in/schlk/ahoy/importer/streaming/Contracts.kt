package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.flow.Flow
import java.io.File

enum class ProviderId { SPOTIFY, TIDAL, YOUTUBE, YOUTUBE_MUSIC, FILE }

sealed interface ProviderInput {
    data class Link(val url: String) : ProviderInput
    data class ExportFile(val file: File) : ProviderInput
    data object SignedIn : ProviderInput
}

data class RemotePlaylist(val remoteId: String, val name: String, val trackCount: Int?)

/** Spec contract: metadata only, never audio or stream addresses. */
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
)

/**
 * The slot where a "song fetcher" would plug in, the job a tool like spotify-dl does.
 *
 * A playlist import only knows the names of the songs. A song fetcher is the piece
 * that would take one of those names and come back with the actual music as a file
 * on the phone. Ahoy leaves this slot empty: it ships no fetcher (see [StubAudioAcquirer]).
 *
 * Whatever fills it would be signed in to the service before it is used, the way
 * you log in to an app once and then just use it.
 */
interface AudioAcquirer {
    /** Which service this fetcher gets songs from, such as Spotify or Tidal. */
    val id: ProviderId

    /**
     * Gets the music for one song and saves it as a file.
     *
     * You hand it a song (its title, artists, album, length and, when known, the ISRC,
     * a worldwide ID code for recordings). It finds that song on the service, downloads
     * it, and saves it in the waiting-room folder `.incoming/` ([incomingDir]). It then
     * says which file it made.
     *
     * It never puts the file in the library itself. Ahoy checks that the file really is
     * music, gives it a proper name and moves it into `Songs/`, where it fills the gap
     * in every playlist that was waiting for it. If the song cannot be found or the
     * download fails, it reports the problem instead of saving anything.
     */
    suspend fun acquire(track: RemoteTrack, incomingDir: File): File
}

/**
 * The empty placeholder that sits in the slot today. It knows which service it stands
 * in for, but it never fetches anything.
 */
class StubAudioAcquirer(override val id: ProviderId) : AudioAcquirer {
    /** Currently says "not available": Ahoy does not yet download music from streaming services. This must be built */
    override suspend fun acquire(track: RemoteTrack, incomingDir: File): File =
        throw UnsupportedOperationException("No audio backend ships with Ahoy")
}
