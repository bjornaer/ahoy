package `in`.schlk.ahoy

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import `in`.schlk.ahoy.downloader.DownloadException
import `in`.schlk.ahoy.library.AhoyDb
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryRoot
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadWorkerTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var db: AhoyDb
    private lateinit var library: Library
    private lateinit var root: LibraryRoot

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        root = object : LibraryRoot { override val dir = tmp.newFolder("root") }
        library = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {})
        root.ensureDirs()
        Unit
    }

    @After fun tearDown() = db.close()

    private fun job() = DownloadJob(
        id = "job", source = "archive", url = "https://archive.org/test", allowedHosts = "archive.org",
        format = "mp3", title = "Title", artist = "Artist", createdAt = 0,
    )

    @Test fun successIsLinkedAndReprocessingDoesNotDuplicate() = runBlocking {
        val playlist = library.importPlaylist("Mix", listOf(WantedTrack("Title", "Artist", null, null, null) to null), null)
        val entry = library.entriesNow(playlist).single().id
        var calls = 0
        val outcome = processDownloadJob(library, job().copy(entryId = entry), downloadFile = { _, file, _ ->
            calls++
            file.writeBytes("ID3 valid audio".toByteArray())
            file
        })
        assertEquals(DownloadOutcome.SUCCESS, outcome)
        val done = library.downloadJob("job")!!
        assertEquals("done", done.state)
        assertEquals(done.songId, library.entriesNow(playlist).single().songId)
        assertTrue(File(root.songs, "job.mp3").isFile)

        processDownloadJob(library, done, downloadFile = { _, _, _ -> error("must not download again") })
        assertEquals(1, calls)
        assertEquals(1, db.dao().liveSongs().size)
    }

    @Test fun retryableAndPermanentFailuresUpdateQueueState() = runBlocking {
        val retry = processDownloadJob(library, job(), downloadFile = { _, _, _ ->
            throw DownloadException(DownloadException.Reason.HTTP_ERROR, "cut", retryable = true)
        })
        assertEquals(DownloadOutcome.RETRY, retry)
        assertEquals("queued", library.downloadJob("job")!!.state)

        val failed = processDownloadJob(library, job(), downloadFile = { _, _, _ ->
            throw DownloadException(DownloadException.Reason.HTTP_ERROR, "bad", retryable = false)
        })
        assertEquals(DownloadOutcome.FAILED, failed)
        assertEquals("failed", library.downloadJob("job")!!.state)
    }
}
