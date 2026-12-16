package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** Public Spotify embed metadata. Audio is sourced separately from close YouTube matches. */
class SpotifyPlaylistProvider(
    private val fetch: (String) -> String = ::fetchSpotifyEmbed,
) : PlaylistProvider {
    override val id = ProviderId.SPOTIFY
    private val loaded = ConcurrentHashMap<String, List<RemoteTrack>>()

    override suspend fun listPlaylists(input: ProviderInput): List<RemotePlaylist> = withContext(Dispatchers.IO) {
        require(input is ProviderInput.Link) { "A Spotify track or playlist URL is required" }
        val uri = spotifyUri(input.url)
        val kind = uri.substringBeforeLast(':').removePrefix("spotify:")
        val id = uri.substringAfterLast(':')
        val root = JSONObject(nextData(fetch("https://open.spotify.com/embed/$kind/$id")))
        val pageProps = root.getJSONObject("props").getJSONObject("pageProps")
        if (pageProps.optInt("status", 200) >= 400) throw IOException("Spotify embed returned an error")
        val entity = pageProps.getJSONObject("state").getJSONObject("data").getJSONObject("entity")
        val tracks = when (kind) {
            "track" -> listOf(trackMetadata(entity))
            "playlist" -> entity.getJSONArray("trackList").let { items ->
                (0 until items.length()).map { index -> trackMetadata(items.getJSONObject(index)) }
            }
            else -> throw IllegalArgumentException("Use a Spotify track or playlist URL")
        }
        val remoteId = entity.optString("uri").ifEmpty { uri }
        loaded[remoteId] = tracks
        val name = entity.optString("title").ifEmpty { entity.optString("name").ifEmpty { "Spotify" } }
        // The embed lists at most 100 tracks. The public page still states the real count, so the
        // summary can say what is missing instead of silently ending halfway through.
        val total = if (kind == "playlist" && tracks.size >= EMBED_TRACK_CAP) {
            runCatching { songCount(fetch("https://open.spotify.com/playlist/$id")) }.getOrNull()?.takeIf { it > tracks.size }
        } else null
        listOf(RemotePlaylist(remoteId, name, tracks.size, total))
    }

    override suspend fun readTracks(playlist: RemotePlaylist): Flow<RemoteTrack> = flow {
        val tracks = loaded[playlist.remoteId] ?: throw IllegalStateException("Load the Spotify URL first")
        for (track in tracks) emit(track)
    }
}

private fun trackMetadata(value: JSONObject): RemoteTrack {
    val uri = value.getString("uri")
    val artists = value.optJSONArray("artists")?.let { items ->
        (0 until items.length()).mapNotNull { items.optJSONObject(it)?.optString("name")?.ifEmpty { null } }
    } ?: listOf(value.optString("subtitle"))
    return RemoteTrack(
        title = value.getString("title"),
        artists = artists.filter { it.isNotBlank() },
        album = null,
        durationMs = value.getLong("duration"),
        isrc = null,
        remoteId = uri,
        pageUrl = uri.replace("spotify:track:", "https://open.spotify.com/track/"),
    )
}

internal fun spotifyUri(raw: String): String {
    val input = raw.trim()
    Regex("spotify:(track|playlist):([A-Za-z0-9]{22})").matchEntire(input)?.let { return it.value }
    val url = try { java.net.URI(input) } catch (_: Exception) { throw IllegalArgumentException("Invalid Spotify URL") }
    require(url.scheme == "https" && url.host == "open.spotify.com") { "Use an open.spotify.com track or playlist URL" }
    val parts = url.path.split('/').filter { it.isNotEmpty() }
    val kind = parts.firstOrNull { it == "track" || it == "playlist" }
        ?: throw IllegalArgumentException("Use a Spotify track or playlist URL")
    val id = parts.getOrNull(parts.indexOf(kind) + 1).orEmpty()
    require(id.length == 22 && id.all { it.isLetterOrDigit() }) { "Invalid Spotify ID" }
    return "spotify:$kind:$id"
}

private const val EMBED_TRACK_CAP = 100

private fun songCount(html: String): Int? =
    Regex("""<meta name="music:song_count" content="(\d+)"""").find(html)?.groupValues?.get(1)?.toIntOrNull()

private fun nextData(html: String): String {
    val match = Regex("""<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(html)
        ?: throw IOException("Spotify embed metadata was not found")
    return match.groupValues[1]
}

private fun fetchSpotifyEmbed(url: String): String {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("Accept", "text/html")
    }
    return try {
        val status = connection.responseCode
        if (status in 300..399) throw IOException("Spotify embed redirected unexpectedly")
        if (status != 200) throw IOException("Spotify embed returned HTTP $status")
        connection.inputStream.bufferedReader().use { it.readText() }
    } finally {
        connection.disconnect()
    }
}
