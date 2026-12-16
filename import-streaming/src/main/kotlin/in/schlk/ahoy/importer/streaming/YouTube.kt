package `in`.schlk.ahoy.importer.streaming

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import `in`.schlk.ahoy.downloader.Checksum
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

internal data class ResolvedYouTubeAudio(val url: String, val headers: Map<String, String>)

/** Result of [YouTubeEngine.update]: [updated] is false when [installed] was already the latest release. */
data class EngineUpdate(val previous: String, val installed: String, val updated: Boolean)

private val GITHUB_HOSTS = setOf("github.com", ".githubusercontent.com")
private const val RELEASES = "https://github.com/yt-dlp/yt-dlp/releases"

object YouTubeEngine {
    @Volatile private var initialized = false

    @Synchronized
    internal fun init(context: Context) {
        if (!initialized) {
            YoutubeDL.getInstance().init(context.applicationContext)
            initialized = true
        }
    }

    /** youtubedl-android copies its bundled yt-dlp here only when the file is missing, so a replacement stays. */
    private fun ytDlpFile(context: Context) = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")

    /** The installed yt-dlp release, e.g. "2026.12.12". Starts Python, so call it off the main thread. */
    fun version(context: Context): String {
        init(context)
        return YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).addOption("--version")).out.trim()
    }

    /** Drops yt-dlp's cached player code and signature data, the first remedy for sudden 403s. */
    fun clearCache(context: Context) {
        init(context)
        runCatching { YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).addOption("--rm-cache-dir")) }
    }

    /**
     * Installs the latest stable yt-dlp from GitHub, only after its SHA-256 matches the release's
     * published SHA2-256SUMS. Every request and redirect stays on GitHub's hosts.
     */
    suspend fun update(context: Context): EngineUpdate = withContext(Dispatchers.IO) {
        val previous = version(context)
        val latest = latestRelease()
        if (latest == previous) return@withContext EngineUpdate(previous, latest, updated = false)
        val target = ytDlpFile(context)
        val sums = File(target.parentFile, "SHA2-256SUMS.part").apply { delete() }
        val part = File(target.parentFile, "yt-dlp.part").apply { delete() }
        try {
            download(DownloadRequest("$RELEASES/download/$latest/SHA2-256SUMS", GITHUB_HOSTS), sums)
            val sha256 = sums.readLines()
                .map { it.trim().split(Regex("""\s+""")) }
                .firstOrNull { it.size == 2 && it[1] == "yt-dlp" }?.get(0)
                ?: throw IOException("The $latest release lists no checksum for yt-dlp")
            download(DownloadRequest("$RELEASES/download/$latest/yt-dlp", GITHUB_HOSTS, Checksum("SHA-256", sha256)), part)
            // Same directory, so the rename is atomic: a running yt-dlp keeps reading the old file.
            if (!part.renameTo(target)) throw IOException("Could not replace yt-dlp")
        } finally {
            sums.delete()
            part.delete()
        }
        clearCache(context)
        EngineUpdate(previous, version(context), updated = true)
    }

    /** GitHub answers /releases/latest with a redirect to /releases/tag/<version>. */
    private fun latestRelease(): String {
        val conn = (URL("$RELEASES/latest").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        try {
            val location = conn.getHeaderField("Location")
            if (conn.responseCode !in 301..308 || location == null) throw IOException("GitHub did not say which yt-dlp release is latest (HTTP ${conn.responseCode})")
            val tag = URL(URL("$RELEASES/latest"), location)
            if (tag.host != "github.com") throw IOException("Unexpected release host ${tag.host}")
            return tag.path.substringAfter("/releases/tag/", "").ifEmpty { throw IOException("Unexpected release link $location") }
        } finally {
            conn.disconnect()
        }
    }

    internal fun read(context: Context, url: String, playlist: Boolean): JSONObject {
        init(context)
        val request = YoutubeDLRequest(url)
            .addOption("--dump-single-json")
            .addOption("--skip-download")
            .addOption("--no-warnings")
            .addOption(if (playlist) "--yes-playlist" else "--no-playlist")
        if (playlist) request.addOption("--flat-playlist")
        return JSONObject(YoutubeDL.getInstance().execute(request).out)
    }

    internal fun resolve(context: Context, url: String): ResolvedYouTubeAudio {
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
