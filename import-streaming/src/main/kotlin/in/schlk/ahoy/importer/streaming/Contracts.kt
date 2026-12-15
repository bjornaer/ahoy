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
 * Extension point for a backend that turns a [RemoteTrack] into an audio file
 * (the shape a spotify-dl style tool would fill). Ahoy ships no implementation.
 * Contract: write only inside [incomingDir] (`.incoming/`), return the finished file;
 * the library validates it and moves it into `Songs/`. Throw on failure.
 * Auth/session belongs in the implementation's constructor.
 */
interface AudioAcquirer {
    val id: ProviderId
    suspend fun acquire(track: RemoteTrack, incomingDir: File): File
}

class StubAudioAcquirer(override val id: ProviderId) : AudioAcquirer {
    override suspend fun acquire(track: RemoteTrack, incomingDir: File): File =
        throw UnsupportedOperationException("No audio backend ships with Ahoy")
}
