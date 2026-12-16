package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A parsed export stays in memory between playlist selection and track reading. */
abstract class ExportPlaylistProvider : PlaylistProvider {
    protected data class ParsedPlaylist(val name: String, val tracks: List<RemoteTrack>)

    private val loaded = ConcurrentHashMap<String, List<RemoteTrack>>()

    protected abstract fun parse(file: File): List<ParsedPlaylist>

    final override suspend fun listPlaylists(input: ProviderInput): List<RemotePlaylist> = withContext(Dispatchers.IO) {
        require(input is ProviderInput.ExportFile) { "An export file is required" }
        require(input.file.isFile) { "Export file does not exist: ${input.file}" }
        val parsed = parse(input.file)
        loaded.clear()
        parsed.mapIndexed { index, playlist ->
            val id = "$id:$index"
            loaded[id] = playlist.tracks
            RemotePlaylist(id, playlist.name, playlist.tracks.size)
        }
    }

    final override suspend fun readTracks(playlist: RemotePlaylist): Flow<RemoteTrack> = flow {
        val tracks = loaded[playlist.remoteId]
            ?: throw IllegalStateException("List the export's playlists before reading its tracks")
        for (track in tracks) emit(track)
    }
}
