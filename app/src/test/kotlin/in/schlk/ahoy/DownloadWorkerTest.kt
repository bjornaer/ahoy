package `in`.schlk.ahoy

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import `in`.schlk.ahoy.downloader.DownloadException
import `in`.schlk.ahoy.importer.free.AudioFormat
import `in`.schlk.ahoy.importer.free.FreeFile
import `in`.schlk.ahoy.importer.free.FreeMusicSource
import `in`.schlk.ahoy.importer.free.FreeTrack
import `in`.schlk.ahoy.importer.free.SourceId
import `in`.schlk.ahoy.importer.streaming.Acquired
import `in`.schlk.ahoy.importer.streaming.AudioAcquirer
import `in`.schlk.ahoy.importer.streaming.ProviderId
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.library.AhoyDb
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryRoot
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.flow.first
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

        val other = streaming.copy(id = "gone", remoteId = "other") // a different video: nothing to reuse
        library.upsert(other)
        val unavailable = object : AudioAcquirer {
            override val id = ProviderId.YOUTUBE
            override suspend fun acquire(track: RemoteTrack, incomingDir: File) = Acquired.Unavailable("No match")
        }
        assertEquals(DownloadOutcome.FAILED, processDownloadJob(library, other, acquirer = unavailable))
        assertEquals("No match", library.downloadJob("gone")!!.error)
    }

    @Test fun theSameTrackForASecondPlaylistLinksTheSongInsteadOfDownloadingAgain() = runBlocking {
        val first = job().copy(source = DownloadWorker.SOURCE_SPOTIFY, url = "", allowedHosts = "", format = "m4a", remoteId = "spotify:track:same")
        library.upsert(first)
        var downloads = 0
        val saving = object : AudioAcquirer {
            override val id = ProviderId.SPOTIFY
            override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired {
                downloads++
                return Acquired.Saved(File(incomingDir, "Artist - Title.m4a").apply { writeBytes("ID3 valid audio".toByteArray()) })
            }
        }
        assertEquals(DownloadOutcome.SUCCESS, processDownloadJob(library, first, acquirer = saving))
        library.clearFinishedDownloads() // the song itself remembers the track
        val second = first.copy(id = "second", createdAt = 1)
        library.upsert(second)
        assertEquals(DownloadOutcome.SUCCESS, processDownloadJob(library, second, acquirer = saving))
        assertEquals(1, downloads)
        assertEquals(library.songs.first().single().id, library.downloadJob("second")!!.songId)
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

    private class FakeSource(override val id: SourceId, private val tracks: List<FreeTrack>) : FreeMusicSource {
        override suspend fun search(query: String, page: Int) = tracks
        override suspend fun files(track: FreeTrack) = track.files
    }

    private fun freeTrack(id: String, title: String, ms: Long, source: SourceId = SourceId.INTERNET_ARCHIVE) = FreeTrack(
        remoteId = id, source = source, title = title, artist = "Billy Joel", album = null, durationMs = ms,
        pageUrl = "https://archive.org/details/$id", licenceUrl = null, termsNote = null, downloadable = true,
        files = listOf(FreeFile("https://archive.org/download/$id/song.mp3", AudioFormat.MP3, null, null, title = title, durationMs = ms)),
    )

    @Test fun freeFallbackTakesOnlyAStrictMatch() = runBlocking {
        val wanted = job().copy(title = "Vienna", artist = "Billy Joel", durationMs = 214_000)
        val live = FakeSource(SourceId.INTERNET_ARCHIVE, listOf(freeTrack("live", "Vienna (Live)", 214_000), freeTrack("long", "Vienna", 260_000)))
        assertEquals(null, findFreeAlternative(listOf(live), wanted))
        val exact = FakeSource(SourceId.INTERNET_ARCHIVE, listOf(freeTrack("studio", "Vienna", 215_500)))
        assertEquals("studio", findFreeAlternative(listOf(live, exact), wanted)?.first?.remoteId)
        assertEquals(null, findFreeAlternative(listOf(exact), wanted.copy(durationMs = null)))
    }

    @Test fun freeFallbackMatchesAOneRecordingArchiveItemByItsTitle() = runBlocking {
        // As archive.org serves 20190512Stonechurchsermon: the song is the item title, the file only has a name.
        val sermon = "Practicing Resurrection"
        val item = freeTrack("20190512Stonechurchsermon", sermon, 895_000).let { track ->
            track.copy(artist = "Rev. Sammie Evans", files = track.files.map { it.copy(title = "2019-05-12-stonechurchsermon") })
        }
        val wanted = job().copy(title = sermon, artist = "Rev. Sammie Evans", durationMs = 894_000)
        assertEquals("20190512Stonechurchsermon", findFreeAlternative(listOf(FakeSource(SourceId.INTERNET_ARCHIVE, listOf(item))), wanted)?.first?.remoteId)
        // The item title doesn't let a different length through.
        assertEquals(null, findFreeAlternative(listOf(FakeSource(SourceId.INTERNET_ARCHIVE, listOf(item))), wanted.copy(durationMs = 700_000)))
    }

    @Test fun unavailableStreamingJobFinishesThroughTheFreeFallback() = runBlocking {
        val streaming = job().copy(source = DownloadWorker.SOURCE_SPOTIFY, url = "", allowedHosts = "", format = "m4a", title = "Vienna", artist = "Billy Joel", durationMs = 214_000)
        library.upsert(streaming)
        val refused = object : AudioAcquirer {
            override val id = ProviderId.SPOTIFY
            override suspend fun acquire(track: RemoteTrack, incomingDir: File) = Acquired.Unavailable("HTTP_ERROR: HTTP 403 from rr1.googlevideo.com")
        }
        val archive = FakeSource(SourceId.INTERNET_ARCHIVE, listOf(freeTrack("studio", "Vienna", 214_000)))
        var fetched: String? = null
        val outcome = processDownloadJob(
            library, streaming, acquirer = refused,
            freeFallback = { j -> findFreeAlternative(listOf(archive), j)?.let { (t, f) -> j.switchedTo(t, f) } },
            downloadFile = { request, file, _ -> fetched = request.url; file.writeBytes("ID3 valid audio".toByteArray()); file },
        )
        assertEquals(DownloadOutcome.SUCCESS, outcome)
        assertEquals("https://archive.org/download/studio/song.mp3", fetched)
        val done = library.downloadJob("job")!!
        assertEquals("done", done.state)
        assertEquals("internet_archive", done.source)
        assertEquals("Vienna", done.title)
    }

    @Test fun aBotCheckStopsAskingYouTubeAndTheSongsCanBeRequeued() = runBlocking {
        var asked = 0
        val youtube = object : AudioAcquirer {
            override val id = ProviderId.YOUTUBE
            override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired {
                asked++
                return Acquired.Unavailable("ERROR: [youtube] a403b: Sign in to confirm you\u2019re not a bot.")
            }
        }
        val guarded = BotCheckBreaker().guard(youtube)
        val jobs = listOf("a", "b").map { job().copy(id = it, source = DownloadWorker.SOURCE_YOUTUBE, remoteId = it) }
        for (job in jobs + job().copy(id = "gone", state = "failed", error = "Video unavailable")) library.upsert(job)
        for (job in jobs) assertEquals(DownloadOutcome.FAILED, processDownloadJob(library, job, acquirer = guarded))
        assertEquals(1, asked)

        assertEquals(2, requeueBotChecked(library))
        assertEquals(listOf("a", "b"), library.pendingDownloads().map { it.id }.sorted())
        assertEquals("failed", library.downloadJob("gone")!!.state)
    }

    @Test fun batchesHoldSongsBackAndReleaseThemInOrder() = runBlocking {
        repeat(BATCH_SIZE * 2 + 1) { library.upsert(job().copy(id = "j$it", createdAt = it.toLong(), state = batchState(it))) }
        assertEquals(BATCH_SIZE, library.pendingDownloads().size)
        assertEquals(BATCH_SIZE * 2 + 1, library.activeDownloadCount.first())

        assertEquals(BATCH_SIZE, library.releaseWaitingDownloads(BATCH_SIZE))
        assertEquals("j${BATCH_SIZE * 2 - 1}", library.pendingDownloads().last().id)
        assertEquals(1, library.waitingDownloadCount())

        library.cancelPendingDownloads()
        assertEquals(0, library.releaseWaitingDownloads(BATCH_SIZE))
    }
}
