package `in`.schlk.ahoy.importer.streaming

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal data class ResolvedYouTubeAudio(val url: String, val headers: Map<String, String>)

internal object YouTubeEngine {
    @Volatile private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (!initialized) {
            YoutubeDL.getInstance().init(context.applicationContext)
            initialized = true
        }
    }

    fun read(context: Context, url: String, playlist: Boolean): JSONObject {
        init(context)
        val request = YoutubeDLRequest(url)
            .addOption("--dump-single-json")
            .addOption("--skip-download")
            .addOption("--no-warnings")
            .addOption(if (playlist) "--yes-playlist" else "--no-playlist")
        if (playlist) request.addOption("--flat-playlist")
        return JSONObject(YoutubeDL.getInstance().execute(request).out)
    }

    fun resolve(context: Context, url: String): ResolvedYouTubeAudio {
        init(context)
        val request = YoutubeDLRequest(url)
            .addOption("--dump-single-json")
            .addOption("--skip-download")
            .addOption("--no-playlist")
            .addOption("--no-warnings")
            .addOption("-f", "bestaudio[ext=m4a][protocol=https]")
        val value = JSONObject(YoutubeDL.getInstance().execute(request).out)
        require(!value.optBoolean("is_live") && value.optString("live_status") != "is_live") { "Livestreams are not supported" }
        val audioUrl = value.optString("url")
        require(value.optString("ext") == "m4a" && value.optString("protocol") == "https") {
            "No direct M4A/AAC stream is available for this video"
        }
        require(value.optString("acodec").let { it.isNotEmpty() && it != "none" }) { "The selected stream has no audio" }
        require(value.optString("vcodec").let { it.isEmpty() || it == "none" }) { "The selected stream is not audio-only" }
        require(audioUrl.isNotEmpty()) { "No direct M4A/AAC stream is available for this video" }
        val headers = value.optJSONObject("http_headers")?.let { json ->
            buildMap {
                for (name in json.keys()) put(name, json.getString(name))
            }
        }.orEmpty()
        return ResolvedYouTubeAudio(audioUrl, headers)
    }
}

class YouTubePlaylistProvider(private val context: Context) : PlaylistProvider {
    override val id = ProviderId.YOUTUBE
    private val loaded = ConcurrentHashMap<String, List<RemoteTrack>>()

    override suspend fun listPlaylists(input: ProviderInput): List<RemotePlaylist> = withContext(Dispatchers.IO) {
        require(input is ProviderInput.Link) { "A YouTube video or playlist URL is required" }
        val url = checkedYouTubeUrl(input.url)
        val playlist = url.query.orEmpty().split('&').any { it.startsWith("list=") }
        val value = YouTubeEngine.read(context, url.toString(), playlist)
        val entries = value.optJSONArray("entries")
        val tracks = if (entries != null) {
            (0 until entries.length()).mapNotNull { index -> remoteTrack(entries.optJSONObject(index)) }
        } else {
            listOfNotNull(remoteTrack(value))
        }
        require(tracks.isNotEmpty()) { "No ordinary videos were found" }
        val id = value.optString("id").ifEmpty {
            URI(url.toString()).query.orEmpty().split('&').firstOrNull { it.startsWith("list=") }?.removePrefix("list=")
                ?: value.optString("webpage_url")
        }
        loaded[id] = tracks
        val name = value.optString("title").ifEmpty { if (entries == null) "YouTube" else "YouTube playlist" }
        listOf(RemotePlaylist(id, name, tracks.size))
    }

    suspend fun search(query: String, count: Int = 5): List<RemoteTrack> = withContext(Dispatchers.IO) {
        require(query.isNotBlank()) { "Empty YouTube search" }
        YouTubeEngine.init(context)
        val request = YoutubeDLRequest("ytsearch${count.coerceIn(1, 10)}:$query")
            .addOption("--dump-single-json")
            .addOption("--flat-playlist")
            .addOption("--skip-download")
            .addOption("--no-playlist")
            .addOption("--no-warnings")
        val value = JSONObject(YoutubeDL.getInstance().execute(request).out)
        val entries = value.optJSONArray("entries") ?: return@withContext emptyList()
        (0 until entries.length()).mapNotNull { index -> remoteTrack(entries.optJSONObject(index)) }
    }

    override suspend fun readTracks(playlist: RemotePlaylist): Flow<RemoteTrack> = flow {
        val tracks = loaded[playlist.remoteId] ?: throw IllegalStateException("Load the YouTube URL first")
        for (track in tracks) emit(track)
    }
}

private fun remoteTrack(value: JSONObject?): RemoteTrack? {
    if (value == null || value.optBoolean("is_live") || value.optString("live_status") == "is_live") return null
    val id = value.optString("id").ifEmpty { return null }
    val pageUrl = value.optString("webpage_url").ifEmpty { "https://www.youtube.com/watch?v=$id" }
    val rawTitle = value.optString("track").ifEmpty { value.optString("title") }
    if (rawTitle.isEmpty()) return null
    var artist = value.optString("artist").ifEmpty { value.optString("channel").ifEmpty { value.optString("uploader") } }
    var title = rawTitle
    if (artist.isEmpty() && " - " in rawTitle) {
        artist = rawTitle.substringBefore(" - ")
        title = rawTitle.substringAfter(" - ")
    }
    title = cleanYouTubeTitle(title, artist)
    return RemoteTrack(
        title = title,
        artists = listOfNotNull(artist.ifEmpty { null }),
        album = value.optString("album").ifEmpty { null },
        durationMs = value.optDouble("duration", Double.NaN).takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).toLong() },
        isrc = null,
        remoteId = id,
        pageUrl = pageUrl,
    )
}

internal fun cleanYouTubeTitle(rawTitle: String, artist: String): String {
    val withoutArtist = if (artist.isNotEmpty() && rawTitle.startsWith("$artist - ", ignoreCase = true)) {
        rawTitle.substring(artist.length + 3)
    } else {
        rawTitle
    }
    return withoutArtist
        .replace(Regex("""[(\[]\s*(official( music)? (video|audio)|lyrics?( video)?)\s*[)\]]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
}

internal fun checkedYouTubeUrl(raw: String): URI {
    val url = try { URI(raw.trim()) } catch (_: Exception) { throw IllegalArgumentException("Invalid YouTube URL") }
    val host = url.host?.lowercase()
    require(url.scheme == "https" && host in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be", "www.youtu.be")) {
        "Use a YouTube or YouTube Music video or playlist URL"
    }
    if (host == "youtu.be" || host == "www.youtu.be") {
        require(url.path.trim('/').isNotEmpty()) { "The YouTube video ID is missing" }
        return url
    }
    val query = url.query.orEmpty()
    val video = query.split('&').any { it.startsWith("v=") }
    val playlist = query.split('&').any { it.startsWith("list=") }
    val path = url.path.orEmpty()
    require(video || playlist || path.startsWith("/shorts/") || path.startsWith("/embed/")) {
        "Use an ordinary YouTube video or playlist, not a channel or livestream URL"
    }
    return url
}
