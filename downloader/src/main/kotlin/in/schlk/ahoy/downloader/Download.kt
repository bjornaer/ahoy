package `in`.schlk.ahoy.downloader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** [algorithm] is a MessageDigest name: "MD5", "SHA-1", "SHA-256". */
data class Checksum(val algorithm: String, val hex: String)

/**
 * [allowedHosts]: exact host names, or entries starting with "." to allow any subdomain
 * (".us.archive.org" matches "ia800300.us.archive.org"). Every redirect is checked too.
 */
data class DownloadRequest(
    val url: String,
    val allowedHosts: Set<String>,
    val checksum: Checksum? = null,
    /** Provider-required headers, repeated on every allowlisted redirect hop. */
    val headers: Map<String, String> = emptyMap(),
    /**
     * Fetch in closed byte ranges of this size. YouTube's servers stall or refuse
     * open-ended requests but serve bounded ranges, which is also what yt-dlp does.
     */
    val chunkSize: Long? = null,
)

/** A refusal or a server answer. Other IOExceptions are network trouble and always retryable. */
class DownloadException(val reason: Reason, detail: String, val retryable: Boolean = false) : Exception("$reason: $detail") {
    enum class Reason { NOT_HTTPS, HOST_NOT_ALLOWED, TOO_MANY_REDIRECTS, HTTP_ERROR, CHECKSUM_MISMATCH }
}

/**
 * Downloads [request] into [part], resuming from the bytes [part] already holds.
 * Returns [part] complete and, when a checksum is given, verified. The caller moves it.
 */
suspend fun download(request: DownloadRequest, part: File, onProgress: (done: Long, total: Long?) -> Unit = { _, _ -> }): File =
    download(request, part, onProgress, requireHttps = true)

// requireHttps=false exists only so tests can use the JDK's plain HTTP server.
internal suspend fun download(
    request: DownloadRequest,
    part: File,
    onProgress: (Long, Long?) -> Unit,
    requireHttps: Boolean,
): File = withContext(Dispatchers.IO) {
    val chunk = request.chunkSize
    if (chunk != null) {
        downloadInChunks(request, part, chunk, onProgress, requireHttps)
        request.checksum?.let { verify(part, it) }
        return@withContext part
    }
    val offset = part.length()
    val conn = connect(request, offset, requireHttps)
    try {
        when (val code = conn.responseCode) {
            HttpURLConnection.HTTP_OK -> {
                part.delete() // server ignored our Range: start over
                copy(conn, part, 0, conn.contentLengthLong.takeIf { it >= 0 }, onProgress)
            }
            HttpURLConnection.HTTP_PARTIAL -> {
                val range = conn.getHeaderField("Content-Range").orEmpty()
                if (!range.startsWith("bytes $offset-")) {
                    part.delete()
                    throw DownloadException(DownloadException.Reason.HTTP_ERROR, "asked from $offset, got '$range'", retryable = true)
                }
                copy(conn, part, offset, range.substringAfter('/').toLongOrNull(), onProgress)
            }
            416 -> {
                // "bytes */<size>": part is complete only if it is exactly that size
                val size = conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                if (size != offset) {
                    part.delete()
                    throw DownloadException(DownloadException.Reason.HTTP_ERROR, "part is $offset bytes, server has $size", retryable = true)
                }
            }
            else -> throw DownloadException(
                DownloadException.Reason.HTTP_ERROR, "HTTP $code from ${conn.url.host}",
                retryable = code >= 500 || code == 429 || code == 408,
            )
        }
    } finally {
        conn.disconnect()
    }
    request.checksum?.let { verify(part, it) }
    part
}

private suspend fun downloadInChunks(request: DownloadRequest, part: File, chunk: Long, onProgress: (Long, Long?) -> Unit, requireHttps: Boolean) {
    var size: Long? = null
    while (true) {
        val offset = part.length()
        if (size != null && offset >= size) return
        val conn = connect(request, offset, requireHttps, rangeEnd = offset + chunk - 1)
        try {
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    // "bytes <from>-<to>/<size>"
                    val range = conn.getHeaderField("Content-Range").orEmpty()
                    val bounds = Regex("""bytes (\d+)-(\d+)/(\d+)""").find(range)?.groupValues
                    if (bounds == null || bounds[1].toLong() != offset) {
                        part.delete()
                        throw DownloadException(DownloadException.Reason.HTTP_ERROR, "asked from $offset, got '$range'", retryable = true)
                    }
                    size = bounds[3].toLong()
                    copy(conn, part, offset, size, onProgress, end = bounds[2].toLong() + 1)
                }
                HttpURLConnection.HTTP_OK -> {
                    // Server ignored Range and sent everything: take it whole.
                    part.delete()
                    copy(conn, part, 0, conn.contentLengthLong.takeIf { it >= 0 }, onProgress)
                    return
                }
                416 -> {
                    val total = conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                    if (total != offset) {
                        part.delete()
                        throw DownloadException(DownloadException.Reason.HTTP_ERROR, "part is $offset bytes, server has $total", retryable = true)
                    }
                    return
                }
                else -> throw DownloadException(
                    DownloadException.Reason.HTTP_ERROR, "HTTP $code from ${conn.url.host}",
                    retryable = code >= 500 || code == 429 || code == 408,
                )
            }
        } finally {
            conn.disconnect()
        }
    }
}

private fun connect(request: DownloadRequest, offset: Long, requireHttps: Boolean, rangeEnd: Long? = null): HttpURLConnection {
    var url = URL(request.url)
    repeat(MAX_REDIRECTS + 1) {
        if (requireHttps && url.protocol != "https") throw DownloadException(DownloadException.Reason.NOT_HTTPS, url.toString())
        if (!hostAllowed(url.host, request.allowedHosts)) throw DownloadException(DownloadException.Reason.HOST_NOT_ALLOWED, url.host)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false // each hop must pass the checks above
            connectTimeout = 15_000
            readTimeout = 30_000
            request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            if (rangeEnd != null) setRequestProperty("Range", "bytes=$offset-$rangeEnd")
            else if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        if (conn.responseCode !in 301..308 || conn.responseCode == 304) return conn
        val location = conn.getHeaderField("Location")
        conn.disconnect()
        url = URL(url, location ?: throw DownloadException(DownloadException.Reason.HTTP_ERROR, "redirect without Location"))
    }
    throw DownloadException(DownloadException.Reason.TOO_MANY_REDIRECTS, request.url)
}

internal fun hostAllowed(host: String, allowed: Set<String>): Boolean {
    val h = host.lowercase()
    return allowed.any { a -> if (a.startsWith(".")) h.endsWith(a) else h == a }
}

/** [total] is the whole file for progress; [end] is where this response must stop. */
private suspend fun copy(conn: HttpURLConnection, part: File, offset: Long, total: Long?, onProgress: (Long, Long?) -> Unit, end: Long? = total) {
    var done = offset
    conn.inputStream.use { input ->
        FileOutputStream(part, offset > 0).use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                kotlin.coroutines.coroutineContext.ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                done += n
                onProgress(done, total)
            }
        }
    }
    // A dropped connection can look like a clean end of stream; the length tells the truth.
    if (end != null && done < end) throw IOException("connection closed at $done of $end bytes")
}

private fun verify(file: File, expected: Checksum) {
    val digest = MessageDigest.getInstance(expected.algorithm)
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    if (!actual.equals(expected.hex, ignoreCase = true)) {
        file.delete() // a bad file can't be resumed into a good one
        throw DownloadException(DownloadException.Reason.CHECKSUM_MISMATCH, "${expected.algorithm} $actual != ${expected.hex}", retryable = true)
    }
}

private const val MAX_REDIRECTS = 5
