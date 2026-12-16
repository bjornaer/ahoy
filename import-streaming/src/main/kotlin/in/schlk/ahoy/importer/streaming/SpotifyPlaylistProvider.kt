package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

class SpotifyPlaylistProvider(val auth: SpotifyDeviceAuth) : PlaylistProvider {
    override val id = ProviderId.SPOTIFY
    private val loaded = ConcurrentHashMap<String, List<RemoteTrack>>()

    override suspend fun listPlaylists(input: ProviderInput): List<RemotePlaylist> = withContext(Dispatchers.IO) {
        require(input is ProviderInput.Link) { "A Spotify track or playlist URL is required" }
        val uri = spotifyUri(input.url)
        val value = SpotifySession.call(auth) { SpotifyNative.read(uri) }
        val tracks = value.getJSONArray("tracks").let { items ->
            (0 until items.length()).map { index -> remoteTrack(items.getJSONObject(index)) }
        }
        val id = value.getString("remoteId")
        loaded[id] = tracks
        listOf(RemotePlaylist(id, value.getString("name"), tracks.size))
    }

    override suspend fun readTracks(playlist: RemotePlaylist): Flow<RemoteTrack> = flow {
        val tracks = loaded[playlist.remoteId] ?: throw IllegalStateException("Load the Spotify URL first")
        for (track in tracks) emit(track)
    }
}

private fun remoteTrack(value: JSONObject) = RemoteTrack(
    title = value.getString("title"),
    artists = value.getJSONArray("artists").let { artists -> (0 until artists.length()).map { artists.getString(it) } },
    album = value.optString("album").ifEmpty { null },
    durationMs = value.getLong("durationMs"),
    isrc = value.optString("isrc").ifEmpty { null },
    remoteId = value.getString("remoteId"),
    pageUrl = value.getString("pageUrl"),
)

internal fun spotifyUri(raw: String): String {
    val input = raw.trim()
    Regex("spotify:(track|playlist):([A-Za-z0-9]{22})").matchEntire(input)?.let { return it.value }
    val url = try { URI(input) } catch (_: Exception) { throw IllegalArgumentException("Invalid Spotify URL") }
    require(url.scheme == "https" && url.host == "open.spotify.com") { "Use an open.spotify.com track or playlist URL" }
    val parts = url.path.split('/').filter { it.isNotEmpty() }
    val kind = parts.firstOrNull { it == "track" || it == "playlist" }
        ?: throw IllegalArgumentException("Use a Spotify track or playlist URL")
    val id = parts.getOrNull(parts.indexOf(kind) + 1).orEmpty()
    require(id.length == 22 && id.all { it.isLetterOrDigit() }) { "Invalid Spotify ID" }
    return "spotify:$kind:$id"
}
