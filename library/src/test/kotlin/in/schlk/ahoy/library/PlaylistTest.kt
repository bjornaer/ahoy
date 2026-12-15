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
}
