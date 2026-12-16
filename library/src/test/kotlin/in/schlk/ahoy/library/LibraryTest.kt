package `in`.schlk.ahoy.library

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: AhoyDb
    private lateinit var lib: Library
    private lateinit var root: LibraryRoot
    private var clock = 1_000_000L
    private val dao get() = db.dao()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        val dir = tmp.newFolder("root")
        root = object : LibraryRoot { override val dir = dir }
        lib = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {}, now = { clock })
        root.ensureDirs()
    }

    @After fun tearDown() = db.close()

    private fun put(name: String, body: String = name, dir: File = root.songs) =
        File(dir, name).apply { parentFile!!.mkdirs(); writeText(body) }

    private fun songs() = runBlocking { dao.liveSongs() }
    private fun song(name: String) = songs().single { it.fileName == name }

    /** One playlist holding [songId] at position 0. Returns the playlist id. */
    private fun playlistWith(songId: String, vararg extra: PlaylistEntry): String = runBlocking {
        dao.insert(Playlist("p", "Mix", 0, 0))
        dao.insert(PlaylistEntry("e0", "p", 0, songId))
        extra.forEach { dao.insert(it) }
        "p"
    }

    private fun entries() = runBlocking { dao.entries("p") }

    @Test fun scanAddsSongWithFileNameFallbackTitle() = runBlocking {
        put("Song One.mp3")
        lib.scan()
        assertEquals("Song One", song("Song One.mp3").title)
    }

    // A2, in the app
    @Test fun renameInAppKeepsIdAndEntries() = runBlocking {
        put("a.mp3"); lib.scan()
        val id = song("a.mp3").id
        playlistWith(id)
        lib.rename(id, "b", alsoTitle = false)
        assertTrue(File(root.songs, "b.mp3").exists())
        assertFalse(File(root.songs, "a.mp3").exists())
        assertEquals(id, song("b.mp3").id)
        assertEquals(id, entries().single().songId)
    }

    // A2, on the PC: the file moves, the scan follows it by hash
    @Test fun renameOnPcKeepsIdAndEntries() = runBlocking {
        put("a.mp3", "same bytes"); lib.scan()
        val id = song("a.mp3").id
        playlistWith(id)
        File(root.songs, "a.mp3").renameTo(File(root.songs, "renamed.mp3"))
        lib.scan()
        assertEquals(id, song("renamed.mp3").id)
        assertEquals(SongState.PRESENT, song("renamed.mp3").state)
        assertEquals(id, entries().single().songId)
    }

    @Test fun renameRejectsBadNames() = runBlocking {
        put("a.mp3"); put("taken.mp3"); lib.scan()
        val id = song("a.mp3").id
        for ((name, problem) in listOf(
            "x/y" to LibraryException.Problem.BAD_CHARACTERS,
            "what?" to LibraryException.Problem.BAD_CHARACTERS,
            "  " to LibraryException.Problem.EMPTY_NAME,
            "é".repeat(100) to LibraryException.Problem.NAME_TOO_LONG,
            "TAKEN" to LibraryException.Problem.NAME_TAKEN,
        )) {
            try { lib.rename(id, name, false); fail(name) } catch (e: LibraryException) { assertEquals(name, problem, e.problem) }
        }
        assertEquals("a.mp3", song("a.mp3").fileName)
    }

    // A3
    @Test fun trashThenRestoreReturnsFileAndEntries() = runBlocking {
        put("a.mp3"); lib.scan()
        val id = song("a.mp3").id
        playlistWith(id)
        lib.trash(id)
        assertFalse(File(root.songs, "a.mp3").exists())
        assertTrue(File(root.trash, "$id.mp3").exists())
        assertEquals(SongState.TRASHED, dao.song(id)!!.state)
        lib.scan() // a scan must not mark a trashed song missing or re-add it
        assertEquals(SongState.TRASHED, dao.song(id)!!.state)

        lib.restore(id)
        assertEquals("a.mp3", dao.song(id)!!.fileName)
        assertTrue(File(root.songs, "a.mp3").exists())
        assertEquals(id, entries().single().songId)
    }

    @Test fun restoreWhenNameTakenAddsNumber() = runBlocking {
        put("a.mp3", "one"); lib.scan()
        val id = song("a.mp3").id
        lib.trash(id)
        put("a.mp3", "two"); lib.scan()
        lib.restore(id)
        assertEquals("a (2).mp3", dao.song(id)!!.fileName)
    }

    @Test fun purgeAfter30DaysKeepsWantedEntriesAndCloseGaps() = runBlocking {
        put("a.mp3", "a"); put("b.mp3", "b"); lib.scan()
        val a = song("a.mp3").id
        val b = song("b.mp3").id
        playlistWith(
            a,
            PlaylistEntry("e1", "p", 1, b),
            PlaylistEntry("e2", "p", 2, a, wantedTitle = "A from import"),
            PlaylistEntry("e3", "p", 3, b),
        )
        lib.trash(a)
        clock += Library.TRASH_KEEP_MS - 1
        lib.purgeExpiredTrash()
        assertTrue(dao.song(a) != null)
        clock += 2
        lib.purgeExpiredTrash()
        assertNull(dao.song(a))
        assertFalse(File(root.trash, "$a.mp3").exists())
        assertEquals(listOf("e1" to 0, "e2" to 1, "e3" to 2), entries().map { it.id to it.position })
        assertNull(entries()[1].songId)
    }

    // A6: crash after the file op, before the db change -> complete
    @Test fun recoverCompletesFinishedFileOp() = runBlocking {
        put("a.mp3"); lib.scan()
        val id = song("a.mp3").id
        dao.insert(Journal("j", JournalKind.RENAME, id, "a.mp3", "b.mp3", clock))
        File(root.songs, "a.mp3").renameTo(File(root.songs, "b.mp3"))
        lib.recover()
        assertEquals("b.mp3", dao.song(id)!!.fileName)
        assertTrue(dao.journal().isEmpty())
    }

    // A6: crash before the file op -> roll back
    @Test fun recoverRollsBackUnstartedFileOp() = runBlocking {
        put("a.mp3"); lib.scan()
        val id = song("a.mp3").id
        dao.insert(Journal("j", JournalKind.TRASH, id, "a.mp3", "$id.mp3", clock))
        lib.recover()
        assertEquals("a.mp3", dao.song(id)!!.fileName)
        assertEquals(SongState.PRESENT, dao.song(id)!!.state)
        assertTrue(dao.journal().isEmpty())
    }

    @Test fun straysMoveIntoSongsWithNumberOnClash() = runBlocking {
        put("x.mp3", "in songs")
        put("x.mp3", "in root", root.dir)
        put("y.flac", "in sub", File(root.dir, "Album"))
        put("notes.txt", "not audio", root.dir)
        lib.scan()
        assertEquals(setOf("x.mp3", "x (2).mp3", "y.flac"), songs().map { it.fileName }.toSet())
        assertTrue(File(root.dir, "notes.txt").exists())
    }

    @Test fun deletedFileGoesMissingAndComesBack() = runBlocking {
        val f = put("a.mp3"); lib.scan()
        val bytes = f.readBytes()
        f.delete(); lib.scan()
        assertEquals(SongState.MISSING, song("a.mp3").state)
        f.writeBytes(bytes); lib.scan()
        assertEquals(SongState.PRESENT, song("a.mp3").state)
    }

    @Test fun ingestRejectsTraversalWithoutDeletingOutsideFile() = runBlocking {
        val outside = File(root.dir.parentFile, "outside.mp3").apply { writeBytes("ID3 valid".toByteArray()) }
        try {
            lib.ingest(File(root.incoming, "../../outside.mp3"), null)
            fail()
        } catch (e: LibraryException) {
            assertEquals(LibraryException.Problem.FILE_OPERATION_FAILED, e.problem)
        }
        assertTrue(outside.exists())
        assertTrue(songs().isEmpty())
    }

    @Test fun ingestDeletesRenamedNonAudio() = runBlocking {
        val fake = put("fake.mp3", "MZ this is not audio", root.incoming)
        try {
            lib.ingest(fake, null)
            fail()
        } catch (e: LibraryException) {
            assertEquals(LibraryException.Problem.FILE_OPERATION_FAILED, e.problem)
        }
        assertFalse(fake.exists())
        assertTrue(songs().isEmpty())
    }

    @Test fun ingestAcceptsAnMp3WithoutId3AndRejectsAFakeRiff() = runBlocking {
        val bare = put("bare.mp3", dir = root.incoming).apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64) + ByteArray(64)) }
        assertEquals("bare.mp3", lib.ingest(bare, null).fileName)
        // RIFF alone is any Windows container (AVI, ANI cursors); only RIFF....WAVE is audio.
        val avi = put("movie.wav", dir = root.incoming).apply { writeBytes("RIFF\u0000\u0000\u0000\u0000AVI LIST".toByteArray()) }
        try {
            lib.ingest(avi, null)
            fail()
        } catch (e: LibraryException) {
            assertEquals(LibraryException.Problem.FILE_OPERATION_FAILED, e.problem)
        }
        assertFalse(avi.exists())
    }

    @Test fun ingestMovesValidAudioAndKeepsProvenance() = runBlocking {
        val incoming = put("song.mp3", dir = root.incoming).apply { writeBytes("ID3 valid audio".toByteArray()) }
        val song = lib.ingest(incoming, Provenance("archive", "https://archive.org/item/x", "https://creativecommons.org/licenses/by/4.0/", "An Artist"))
        assertEquals("song.mp3", song.fileName)
        assertTrue(File(root.songs, "song.mp3").exists())
        assertFalse(incoming.exists())
        assertEquals("archive", song.source)
        assertEquals("https://archive.org/item/x", song.sourceUrl)
        assertEquals("https://creativecommons.org/licenses/by/4.0/", song.licenceUrl)
        assertEquals("An Artist", song.credit)
    }

    @Test fun recoverCompletesIngestWithProvenance() = runBlocking {
        val incoming = put("song.mp3", dir = root.incoming).apply { writeBytes("ID3 valid audio".toByteArray()) }
        val provenance = JSONObject()
            .put("source", "jamendo")
            .put("sourceUrl", "https://jamendo.com/track/1")
            .put("licenceUrl", "https://creativecommons.org/licenses/by-nc/4.0/")
            .put("credit", "An Artist")
            .toString()
        dao.insert(Journal("j", JournalKind.INGEST, "song-id", incoming.name, "song.mp3", clock, provenance))
        incoming.renameTo(File(root.songs, "song.mp3"))
        lib.recover()
        val song = dao.song("song-id")!!
        assertEquals("song.mp3", song.fileName)
        assertEquals("jamendo", song.source)
        assertEquals("An Artist", song.credit)
        assertTrue(dao.journal().isEmpty())
    }

    @Test fun restoreEntryPutsItBackWhereItWas() = runBlocking {
        val id = lib.importPlaylist("Undo", listOf("A", "B", "C").map { WantedTrack(it, "Artist", null, null, null) to null }, null)
        val removed = lib.entriesNow(id)[1]
        lib.removeEntries(id, listOf(removed.id))
        assertEquals(listOf("A", "C"), lib.entriesNow(id).map { it.wantedTitle })
        lib.restoreEntry(removed)
        assertEquals(listOf("A", "B", "C"), lib.entriesNow(id).map { it.wantedTitle })
        assertEquals(listOf(0, 1, 2), lib.entriesNow(id).map { it.position })
        lib.restoreEntry(removed) // a second Undo tap must not duplicate it
        assertEquals(3, lib.entriesNow(id).size)
    }

    @Test fun cancelKeepsPartialFilesUntilTheJobIsRemoved() = runBlocking {
        val job = DownloadJob(id = "j1", source = "internet_archive", url = "https://archive.org/x.mp3", allowedHosts = "archive.org",
            format = "mp3", title = "X", artist = "A", createdAt = 1, state = "queued")
        lib.upsert(job)
        val part = File(root.incoming.apply { mkdirs() }, "j1.part").apply { writeText("half") }
        lib.cancelPendingDownloads()
        assertEquals("failed", lib.downloadJob("j1")?.state)
        assertEquals(DOWNLOAD_CANCELLED, lib.downloadJob("j1")?.error)
        assertTrue(part.exists()) // Retry resumes from it
        lib.deleteDownload("j1")
        assertFalse(part.exists())
    }
}
