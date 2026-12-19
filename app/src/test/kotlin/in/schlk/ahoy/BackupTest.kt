package `in`.schlk.ahoy

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import `in`.schlk.ahoy.library.AhoyDb
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.LibraryRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AhoyDb
    private lateinit var library: Library
    private lateinit var root: LibraryRoot

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AhoyDb::class.java).build()
        root = object : LibraryRoot { override val dir = tmp.newFolder("root") }
        library = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {})
        root.ensureDirs()
        for (name in listOf("a", "b")) File(root.songs, "$name.mp3").writeText(name)
        library.scan()
    }

    @After fun tearDown() = db.close()

    private suspend fun song(title: String) = library.songs.first().single { it.title == title }
    private suspend fun backup() = ByteArrayOutputStream().also { writeBackup(context, library, it) }.toByteArray()
    private suspend fun restore(bytes: ByteArray) = restoreBackup(context, library, bytes.inputStream()) {}
    private fun zipOf(name: String, body: ByteArray) =
        ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { it.putNextEntry(ZipEntry(name)); it.write(body) } }.toByteArray()

    @Test fun restoreBringsTheLibraryBackAndWipesWhatCameLater() = runBlocking {
        val a = song("a").id
        val b = song("b").id
        library.setSongMetadata(a, "Edited", "Artist", "")
        val mix = library.createPlaylist("Mix")
        library.addToPlaylist(mix, listOf(b, a))
        artFile(context, a).writeText("cover")
        val saved = backup()

        library.deletePlaylist(mix)
        library.createPlaylist("Later")
        library.setSongMetadata(a, "Wrong", "", "")
        library.trash(b)
        artFile(context, a).delete()
        library.upsert(DownloadJob("j", "youtube", "", "", format = "m4a", title = "t", artist = "", createdAt = 0))
        File(root.songs, "a.mp3").setLastModified(1_000_000) // as after copying to another phone

        restore(saved)

        assertEquals(listOf("Mix"), library.playlists.first().map { it.playlist.name })
        assertEquals(listOf(b, a), library.entriesNow(mix).map { it.songId })
        assertEquals(a, song("Edited").id)
        assertTrue(library.songs.first().all { it.state == "present" })
        assertTrue(File(root.songs, "b.mp3").isFile)
        assertEquals("cover", artFile(context, a).readText())
        assertEquals(0, library.activeDownloadCount.first())
        assertFalse(File(root.playlists, "Later.m3u8").exists())
    }

    @Test fun aWrongFileLeavesTheLibraryAlone() = runBlocking {
        val good = backup()
        val bad = listOf(
            "not a zip".toByteArray(), ByteArray(0), good.copyOf(good.size / 2),
            zipOf("photo.jpg", ByteArray(10)), zipOf("ahoy.db", "junk".repeat(2_000).toByteArray()), zipOf("ahoy.db", ByteArray(0)),
        )
        for (bytes in bad) assertThrows(BadBackupException::class.java) { runBlocking { restore(bytes) } }
        assertEquals(setOf("a", "b"), library.songs.first().map { it.title }.toSet())
    }

    @Test fun aCraftedBackupCannotPointOutsideTheLibrary() = runBlocking {
        val file = File(context.cacheDir, "crafted.db").also { library.snapshotTo(it) }
        android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, 0).use { it.execSQL("UPDATE song SET file_name = '../../x.mp3' WHERE title = 'a'") }
        assertThrows(LibraryException::class.java) { runBlocking { restore(zipOf("ahoy.db", file.readBytes())) } }
        assertEquals("a.mp3", song("a").fileName)
    }
}
