package `in`.schlk.ahoy.library

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
class PlaylistTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: AhoyDb
    private lateinit var lib: Library
    private lateinit var root: LibraryRoot
    private val dao get() = db.dao()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        val dir = tmp.newFolder("root")
        root = object : LibraryRoot { override val dir = dir }
        lib = Library(db, root, readTags = { Tags("T ${it.nameWithoutExtension}", "Art", null, null, 61_000) }, writeTitle = { _, _ -> false }, onFilesChanged = {})
        root.ensureDirs()
    }

    @After fun tearDown() = db.close()

    private fun song(name: String): String = runBlocking {
        File(root.songs, name).writeText(name)
        lib.scan()
        dao.liveSongs().single { it.fileName == name }.id
    }

    private fun m3u(name: String) = File(root.playlists, "$name.m3u8").readText()
    private fun order(playlistId: String) = runBlocking { dao.entries(playlistId).map { it.songId to it.position } }

    // A1
    @Test fun oneSongInThreePlaylistsIsStoredOnce() = runBlocking {
        val id = song("a.mp3")
        for (name in listOf("One", "Two", "Three")) lib.addToPlaylist(lib.createPlaylist(name), listOf(id))
        assertEquals(1, root.songs.listFiles()!!.size)
        for (name in listOf("One", "Two", "Three")) {
            assertEquals("#EXTM3U\n#EXTINF:61,Art - T a\n../Songs/a.mp3\n", m3u(name))
        }
    }

    // A4
    @Test fun deletingPlaylistsFolderAndRebuildingGivesIdenticalFiles() = runBlocking {
        val a = song("a.mp3")
        val b = song("b.mp3")
        val p = lib.createPlaylist("Mix")
        lib.addToPlaylist(p, listOf(b, a, b))
        lib.createPlaylist("Empty")
        val before = root.playlists.listFiles()!!.associate { it.name to it.readText() }
        root.playlists.deleteRecursively()
        lib.rebuildPlaylistFiles()
        assertEquals(before, root.playlists.listFiles()!!.associate { it.name to it.readText() })
    }

    @Test fun renamingAndTrashingASongRewritesTheFile() = runBlocking {
        val a = song("a.mp3")
        val p = lib.createPlaylist("Mix")
        lib.addToPlaylist(p, listOf(a))
        lib.rename(a, "z", alsoTitle = false)
        assertTrue(m3u("Mix").contains("../Songs/z.mp3"))
        lib.trash(a)
        assertEquals("#EXTM3U\n# missing: Art - T a\n", m3u("Mix"))
        lib.restore(a)
        assertTrue(m3u("Mix").contains("../Songs/z.mp3"))
    }

    @Test fun removeAndReorderKeepPositionsGapless() = runBlocking {
        val a = song("a.mp3"); val b = song("b.mp3"); val c = song("c.mp3")
        val p = lib.createPlaylist("Mix")
        lib.addToPlaylist(p, listOf(a, b, c))
        val ids = dao.entries(p).map { it.id }
        lib.reorder(p, listOf(ids[2], ids[0], ids[1]))
        assertEquals(listOf(c to 0, a to 1, b to 2), order(p))
        lib.removeEntries(p, listOf(ids[0]))
        assertEquals(listOf(c to 0, b to 1), order(p))
        lib.reorder(p, ids) // stale order from before the removal: ignored
        assertEquals(listOf(c to 0, b to 1), order(p))
    }

    @Test fun renameAndDeletePlaylistMoveAndRemoveItsFile() = runBlocking {
        val p = lib.createPlaylist("Mix")
        try { lib.createPlaylist("mix"); fail() } catch (e: LibraryException) { assertEquals(LibraryException.Problem.NAME_TAKEN, e.problem) }
        try { lib.createPlaylist("a/b"); fail() } catch (e: LibraryException) { assertEquals(LibraryException.Problem.BAD_CHARACTERS, e.problem) }
        lib.renamePlaylist(p, "Road trip")
        assertFalse(File(root.playlists, "Mix.m3u8").exists())
        assertTrue(File(root.playlists, "Road trip.m3u8").exists())
        lib.deletePlaylist(p)
        assertFalse(File(root.playlists, "Road trip.m3u8").exists())
        assertTrue(dao.allPlaylists().isEmpty())
    }

    // S1
    @Test fun importPlaylistKeepsOrderAndFortyMissingEntries() = runBlocking {
        for (i in 0 until 60) File(root.songs, "$i.mp3").writeText("$i")
        lib.scan()
        val ids = dao.liveSongs().associate { it.title.removePrefix("T ").toInt() to it.id }
        val wanted = (0 until 100).map { i ->
            WantedTrack("Track $i", "Artist", "Album", 100_000L + i, null) to if (i < 60) ids.getValue(i) else null
        }
        val p = lib.importPlaylist("Streaming", wanted, null)
        val entries = dao.entries(p)
        assertEquals(100, entries.size)
        assertEquals((0 until 100).toList(), entries.map { it.position })
        assertEquals(60, entries.count { it.songId != null })
        assertEquals(40, entries.count { it.songId == null })
        assertEquals((0 until 100).map { "Track $it" }, entries.map { it.wantedTitle })
        assertEquals(40, m3u("Streaming").lines().count { it.startsWith("# missing:") })
    }

    // S2
    @Test fun scanFillsWantedEntryWhenMatchingFileArrives() = runBlocking {
        val p = lib.importPlaylist(
            "Streaming",
            listOf(WantedTrack("T later", "Art", null, 61_000, null) to null),
            null,
        )
        assertTrue(m3u("Streaming").contains("# missing: Art - T later"))
        File(root.songs, "later.mp3").writeText("audio")
        lib.scan()
        val entry = dao.entries(p).single()
        assertEquals(dao.liveSongs().single { it.fileName == "later.mp3" }.id, entry.songId)
        assertFalse(m3u("Streaming").contains("# missing:"))
    }

    @Test fun importPlaylistMergeAppendsWithoutDroppingWantedMetadata() = runBlocking {
        val existing = song("a.mp3")
        val p = lib.importPlaylist("Mix", listOf(WantedTrack("One", "Artist", null, null, null) to existing), null)
        lib.importPlaylist("Ignored", listOf(WantedTrack("Two", "Artist", null, null, null, "SPOTIFY", "spotify:track:two", "https://open.spotify.com/track/two") to null), p)
        val entries = dao.entries(p)
        assertEquals(listOf(existing, null), entries.map { it.songId })
        assertEquals(listOf("One", "Two"), entries.map { it.wantedTitle })
        assertEquals(listOf(0, 1), entries.map { it.position })
        assertEquals("SPOTIFY", entries[1].wantedSource)
        assertEquals("spotify:track:two", entries[1].wantedRemoteId)
        assertEquals("https://open.spotify.com/track/two", entries[1].wantedPageUrl)
    }

    @Test fun scanPurgesOnlyExpiredUnmatchedYouTubeEntries() = runBlocking {
        val p = lib.importPlaylist("Mix", listOf(WantedTrack("Video", "Channel", null, null, null, "YOUTUBE", "video", "https://youtube.com/watch?v=video") to null), null)
        val entry = dao.entries(p).single()
        assertTrue(entry.expiresAt != null)
        dao.update(entry.copy(expiresAt = 1))
        lib.scan()
        assertTrue(dao.entries(p).isEmpty())
    }

    @Test fun assignSongLinksAnExistingWantedEntry() = runBlocking {
        val p = lib.importPlaylist("Mix", listOf(WantedTrack("T a", "Art", null, 61_000, null) to null), null)
        val id = song("a.mp3")
        lib.assignSong(dao.entries(p).single().id, id)
        assertEquals(id, dao.entries(p).single().songId)
        assertFalse(m3u("Mix").contains("# missing:"))
    }

    @Test fun suggestedNamesAreValidAndFree() = runBlocking {
        assertEquals("Sermon - Set Apart", lib.suggestPlaylistName("Sermon: Set Apart"))
        assertEquals("AC-DC Live", lib.suggestPlaylistName("AC/DC Live?"))
        lib.createPlaylist("Road trip")
        assertEquals("Road trip (2)", lib.suggestPlaylistName("Road trip"))
        assertEquals("Playlist", lib.suggestPlaylistName(" ??? "))
        val long = lib.suggestPlaylistName("x".repeat(500))
        lib.createPlaylist(long) // must not throw NAME_TOO_LONG
        Unit
    }
}
