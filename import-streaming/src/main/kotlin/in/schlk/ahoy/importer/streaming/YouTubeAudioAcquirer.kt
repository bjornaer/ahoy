package `in`.schlk.ahoy.importer.streaming

import android.content.Context
import `in`.schlk.ahoy.downloader.DownloadException
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

private val YOUTUBE_CDN_HOSTS = setOf(".googlevideo.com")

/** yt-dlp's own chunk size: YouTube stalls or refuses open-ended requests but serves closed ranges. */
private const val CHUNK_BYTES = 10L shl 20

/** Fresh URLs tried after a 403/410; YouTube refuses some signed URLs and accepts the next one. */
private const val REFUSED_RETRIES = 2

class YouTubeAudioAcquirer(private val context: Context) : AudioAcquirer {
    override val id = ProviderId.YOUTUBE

    override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired = withContext(Dispatchers.IO) {
        val id = track.remoteId ?: return@withContext Acquired.Unavailable("This entry has no YouTube video ID")
        val pageUrl = track.pageUrl ?: "https://www.youtube.com/watch?v=$id"
        incomingDir.mkdirs()
        val part = File(incomingDir, "youtube-$id.part")
        val output = File(incomingDir, safeYouTubeFileName(track))
        try {
            var attempt = 0
            while (true) {
                val resolved = YouTubeEngine.resolve(context, pageUrl)
                val host = URI(resolved.url).host?.lowercase().orEmpty()
                if (!host.endsWith(".googlevideo.com")) return@withContext Acquired.Unavailable("YouTube returned an unsupported audio host")
                try {
                    download(DownloadRequest(resolved.url, YOUTUBE_CDN_HOSTS, headers = resolved.headers, chunkSize = CHUNK_BYTES), part)
                    output.delete()
                    if (!part.renameTo(output)) return@withContext Acquired.Unavailable("Could not move the downloaded audio into place")
                    return@withContext Acquired.Saved(output)
                } catch (e: DownloadException) {
                    val refused = e.message.orEmpty().let { "403" in it || "410" in it }
                    if (!refused || attempt >= REFUSED_RETRIES) return@withContext Acquired.Unavailable(e.message ?: "YouTube audio is unavailable")
                    part.delete() // a fresh signed URL must not resume bytes from a refused one
                    attempt++
                    // Last try: also drop yt-dlp's cached player data, which goes stale when YouTube changes.
                    if (attempt == REFUSED_RETRIES) YouTubeEngine.clearCache(context)
                    delay(attempt * 3_000L)
                }
            }
            Acquired.Unavailable("YouTube audio is unavailable")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Acquired.Unavailable(e.message ?: "YouTube audio is unavailable")
        }
    }
}

private fun safeYouTubeFileName(track: RemoteTrack): String {
    val raw = "${track.artists.joinToString(", ")} - ${track.title}".trim().ifEmpty { "YouTube track" }
    val out = StringBuilder()
    for (char in raw) {
        val clean = if (char in "/\\:*?\"<>|" || char < ' ') '_' else char
        if ((out.toString() + clean).toByteArray(Charsets.UTF_8).size > 160) break
        out.append(clean)
    }
    return "${out.toString().trim().ifEmpty { "YouTube track" }}.m4a"
}
