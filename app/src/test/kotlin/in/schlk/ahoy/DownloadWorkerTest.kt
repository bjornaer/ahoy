package `in`.schlk.ahoy

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import `in`.schlk.ahoy.downloader.DownloadException
import `in`.schlk.ahoy.importer.streaming.Acquired
import `in`.schlk.ahoy.importer.streaming.AudioAcquirer
import `in`.schlk.ahoy.importer.streaming.ProviderId
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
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
        library.upsert(job().copy(entryId = entry))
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
        library.upsert(job())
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

    @Test fun streamingJobsGoThroughTheAcquirerAndUnavailableFails() = runBlocking {
        val streaming = job().copy(source = DownloadWorker.SOURCE_YOUTUBE, url = "", allowedHosts = "", format = "m4a", remoteId = "abc123")
        library.upsert(streaming)
        var asked: RemoteTrack? = null
        val saving = object : AudioAcquirer {
            override val id = ProviderId.YOUTUBE
            override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired {
                asked = track
                return Acquired.Saved(File(incomingDir, "Artist - Title.m4a").apply { writeBytes("ID3 valid audio".toByteArray()) })
            }
        }
        val outcome = processDownloadJob(library, streaming, acquirer = saving, downloadFile = { _, _, _ -> error("acquirer jobs never use HTTP") })
        assertEquals(DownloadOutcome.SUCCESS, outcome)
        assertEquals("abc123", asked?.remoteId)
        assertEquals("done", library.downloadJob("job")!!.state)

        library.upsert(streaming.copy(id = "gone"))
        val unavailable = object : AudioAcquirer {
            override val id = ProviderId.YOUTUBE
            override suspend fun acquire(track: RemoteTrack, incomingDir: File) = Acquired.Unavailable("No match")
        }
        assertEquals(DownloadOutcome.FAILED, processDownloadJob(library, streaming.copy(id = "gone"), acquirer = unavailable))
        assertEquals("No match", library.downloadJob("gone")!!.error)
    }

    @Test fun removedJobIsSkipped() = runBlocking {
        val outcome = processDownloadJob(library, job(), downloadFile = { _, _, _ -> error("removed jobs must not download") })
        assertEquals(DownloadOutcome.SUCCESS, outcome)
    }

    @Test fun removedPlaylistEntryDoesNotFailAFinishedDownload() = runBlocking {
        library.upsert(job().copy(entryId = "entry-that-was-removed"))
        val outcome = processDownloadJob(library, job(), downloadFile = { _, file, _ ->
            file.writeBytes("ID3 valid audio".toByteArray())
            file
        })
        assertEquals(DownloadOutcome.SUCCESS, outcome)
        assertEquals("done", library.downloadJob("job")!!.state)
    }
}
