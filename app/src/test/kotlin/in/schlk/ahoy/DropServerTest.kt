package `in`.schlk.ahoy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder

class DropServerTest {
    @get:Rule val temp = TemporaryFolder()

    private val loopback = InetAddress.getLoopbackAddress()

    private fun request(server: DropServer, path: String, method: String = "GET", code: String? = null, name: String? = null, body: ByteArray? = null): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        code?.let { connection.setRequestProperty("X-Ahoy-Code", it) }
        name?.let { connection.setRequestProperty("X-Ahoy-Name", URLEncoder.encode(it, "UTF-8")) }
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            runCatching { connection.outputStream.use { it.write(body) } }
        }
        val status = connection.responseCode
        val text = (if (status < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText().orEmpty()
        return status to text
    }

    /** Runs [block] against a live server, then cancels it as leaving the screen would. */
    private fun withServer(ingest: suspend (File) -> String, block: suspend CoroutineScope.(DropServer, File) -> Unit) = runBlocking {
        val incoming = temp.newFolder(".incoming")
        val server = DropServer.open(loopback, incoming, ingest)
        val running = async(Dispatchers.IO) { server.run() }
        try { block(server, incoming) } finally { running.cancel() }
    }

    @Test
    fun aPathInTheNameCannotLeaveIncoming() {
        val received = mutableListOf<File>()
        withServer(ingest = { file -> received += file; file.name }) { server, incoming ->
            val (status, body) = request(server, "/upload", "PUT", server.code, "../../x.mp3", ByteArray(1000) { 1 })
            assertEquals(201, status)
            assertEquals("x.mp3", body)
            assertEquals(incoming.canonicalFile, received.single().canonicalFile.parentFile)
            assertEquals(1000L, received.single().length())
        }
    }

    @Test
    fun nonAudioNamesAreRefusedBeforeAnythingIsWritten() {
        withServer(ingest = { error("must not be called") }) { server, incoming ->
            assertEquals(415, request(server, "/upload", "PUT", server.code, "setup.exe", ByteArray(10)).first)
            assertTrue(incoming.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun aRenamedNonAudioFileIsRejectedAndRemoved() {
        // Library.ingest throws for a file without an audio signature; the server must not leave it behind.
        withServer(ingest = { throw IllegalStateException("not audio") }) { server, incoming ->
            assertEquals(422, request(server, "/upload", "PUT", server.code, "virus.mp3", "MZ fake exe".toByteArray()).first)
            assertTrue(incoming.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun fiveWrongCodesStopTheServer() = runBlocking {
        val server = DropServer.open(loopback, temp.newFolder(".incoming"), ingest = { it.name })
        val running = async(Dispatchers.IO) { server.run() }
        val wrong = if (server.code == "000000") "111111" else "000000"
        repeat(5) { assertEquals(403, request(server, "/check", code = wrong).first) }
        assertEquals(DropStop.TOO_MANY_TRIES, withTimeout(5_000) { running.await() })
    }

    @Test
    fun theRightCodePassesTheCheckAndThePageHasNoOtherRoutes() {
        withServer(ingest = { it.name }) { server, _ ->
            assertEquals(204, request(server, "/check", code = server.code).first)
            val (status, page) = request(server, "/")
            assertEquals(200, status)
            assertTrue("Send songs to Ahoy" in page)
            assertEquals(404, request(server, "/Songs/").first)
            assertEquals(405, request(server, "/upload").first)
        }
    }

    @Test
    fun anIdleServerStopsByItself() = runBlocking {
        val server = DropServer.open(loopback, temp.newFolder(".incoming"), ingest = { it.name }, idleMs = 200)
        assertEquals(DropStop.IDLE, withTimeout(5_000) { server.run() })
    }
}
