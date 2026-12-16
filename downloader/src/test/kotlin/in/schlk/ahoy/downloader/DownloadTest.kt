package `in`.schlk.ahoy.downloader

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlin.random.Random

class DownloadTest {
    private val body = Random(1).nextBytes(300_000)
    private val md5 = MessageDigest.getInstance("MD5").digest(body).joinToString("") { "%02x".format(it) }
    private var cutFirstResponse = true
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/song") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (range == null) {
                ex.sendResponseHeaders(200, body.size.toLong())
                val n = if (cutFirstResponse) body.size / 2 else body.size
                runCatching { ex.responseBody.write(body, 0, n); ex.close() } // short close drops the socket
            } else {
                val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                ex.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
                ex.sendResponseHeaders(206, (body.size - from).toLong())
                ex.responseBody.use { it.write(body, from, body.size - from) }
            }
        }
        // Like YouTube: only closed ranges of at most 100 kB are served.
        createContext("/chunked") { ex ->
            val range = Regex("""bytes=(\d+)-(\d+)""").find(ex.requestHeaders.getFirst("Range").orEmpty())?.groupValues
            val from = range?.get(1)?.toInt()
            val to = range?.get(2)?.toInt()?.coerceAtMost(body.size - 1)
            if (from == null || to == null || to - from + 1 > 100_000) {
                ex.sendResponseHeaders(403, -1); ex.close()
            } else {
                ex.responseHeaders.add("Content-Range", "bytes $from-$to/${body.size}")
                ex.sendResponseHeaders(206, (to - from + 1).toLong())
                ex.responseBody.use { it.write(body, from, to - from + 1) }
            }
        }
        createContext("/hop") { ex ->
            ex.responseHeaders.add("Location", "http://evil.example/song")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        createContext("/headers") { ex ->
            if (ex.requestHeaders.getFirst("X-Ahoy-Test") == "present") {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                ex.sendResponseHeaders(403, -1)
                ex.close()
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val part = File.createTempFile("ahoy", ".part")

    @After fun stop() { server.stop(0); part.delete() }

    private fun get(path: String, checksum: Checksum? = Checksum("MD5", md5), headers: Map<String, String> = emptyMap()) = runBlocking {
        download(DownloadRequest("$base$path", setOf("127.0.0.1"), checksum, headers), part, { _, _ -> }, requireHttps = false)
    }

    @Test fun cutOffDownloadResumesAndPassesChecksum() {
        part.delete()
        try { get("/song"); fail("first attempt should be cut off") } catch (_: IOException) {}
        assertTrue(part.length() in 1 until body.size)
        get("/song")
        assertArrayEquals(body, part.readBytes())
    }

    @Test fun checksumMismatchDeletesPart() {
        cutFirstResponse = false
        part.delete()
        try { get("/song", Checksum("MD5", "00")); fail() } catch (e: DownloadException) {
            assertEquals(DownloadException.Reason.CHECKSUM_MISMATCH, e.reason)
        }
        assertFalse(part.exists())
    }

    @Test fun redirectToForeignHostIsRefused() {
        try { get("/hop"); fail() } catch (e: DownloadException) {
            assertEquals(DownloadException.Reason.HOST_NOT_ALLOWED, e.reason)
        }
    }

    @Test fun plainHttpRefusedInProduction() {
        try { runBlocking { download(DownloadRequest("$base/song", setOf("127.0.0.1")), part) }; fail() } catch (e: DownloadException) {
            assertEquals(DownloadException.Reason.NOT_HTTPS, e.reason)
        }
    }

    @Test fun providerHeadersAreSentOnDownload() {
        part.delete()
        get("/headers", headers = mapOf("X-Ahoy-Test" to "present"))
        assertArrayEquals(body, part.readBytes())
    }

    @Test fun suffixEntriesMatchSubdomainsOnly() {
        assertTrue(hostAllowed("ia800300.us.archive.org", setOf(".us.archive.org")))
        assertFalse(hostAllowed("evilus.archive.org", setOf(".us.archive.org")))
        assertFalse(hostAllowed("archive.org.evil.com", setOf("archive.org")))
    }

    @Test fun chunkedDownloadAssemblesClosedRanges() {
        part.delete()
        val seen = mutableListOf<Long>()
        runBlocking {
            download(DownloadRequest("$base/chunked", setOf("127.0.0.1"), Checksum("MD5", md5), chunkSize = 100_000), part, { done, _ -> seen += done }, requireHttps = false)
        }
        assertArrayEquals(body, part.readBytes())
        assertEquals(body.size.toLong(), seen.last())
    }

    @Test fun unchunkedRequestIsRefusedByChunkOnlyServer() {
        part.delete()
        try { get("/chunked"); fail() } catch (e: DownloadException) {
            assertEquals(DownloadException.Reason.HTTP_ERROR, e.reason)
        }
    }
}
