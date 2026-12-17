package `in`.schlk.ahoy.library

import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AhoyDb::class.java)

    @Test fun journalProvenanceIsAddedWithoutLosingRows() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-test"
        context.deleteDatabase(name)
        helper.createDatabase(name, 1).apply {
            execSQL("INSERT INTO journal (id, kind, song_id, from_name, to_name, created_at) VALUES ('j', 'rename', 's', 'a.mp3', 'b.mp3', 42)")
            close()
        }
        helper.runMigrationsAndValidate(name, 2, true, AhoyDb.MIGRATION_1_2).apply {
            query("SELECT song_id, created_at, provenance FROM journal WHERE id = 'j'").use {
                it.moveToFirst()
                assertEquals("s", it.getString(0))
                assertEquals(42L, it.getLong(1))
                assertNull(it.getString(2))
            }
            close()
        }
        context.deleteDatabase(name)
    }

    @Test fun wantedProviderIdentityIsAddedWithoutLosingEntries() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-provider-test"
        context.deleteDatabase(name)
        helper.createDatabase(name, 2).apply {
            execSQL("INSERT INTO playlist (id, name, created_at, updated_at) VALUES ('p', 'Mix', 1, 1)")
            execSQL("INSERT INTO playlist_entry (id, playlist_id, position, wanted_title) VALUES ('e', 'p', 0, 'Song')")
            close()
        }
        helper.runMigrationsAndValidate(name, 3, true, AhoyDb.MIGRATION_2_3).apply {
            query("SELECT wanted_title, wanted_source, wanted_remote_id, wanted_page_url FROM playlist_entry WHERE id = 'e'").use {
                it.moveToFirst()
                assertEquals("Song", it.getString(0))
                assertNull(it.getString(1))
                assertNull(it.getString(2))
                assertNull(it.getString(3))
            }
            close()
        }
        context.deleteDatabase(name)
    }

    @Test fun downloadQueueIsCreatedAtVersionFour() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-download-test"
        context.deleteDatabase(name)
        helper.createDatabase(name, 3).close()
        helper.runMigrationsAndValidate(name, 4, true, AhoyDb.MIGRATION_3_4).apply {
            execSQL("INSERT INTO download_job (id, source, url, allowed_hosts, format, title, artist, state, bytes_done, created_at) VALUES ('j', 'archive', 'https://archive.org/file', 'archive.org', 'mp3', 'Title', 'Artist', 'queued', 0, 1)")
            query("SELECT state, title FROM download_job WHERE id = 'j'").use {
                it.moveToFirst()
                assertEquals("queued", it.getString(0))
                assertEquals("Title", it.getString(1))
            }
            close()
        }
        context.deleteDatabase(name)
    }

    @Test fun downloadJobsGainRemoteIdAndIsrcAtVersionFive() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-download-remote-test"
        context.deleteDatabase(name)
        helper.createDatabase(name, 4).apply {
            execSQL("INSERT INTO download_job (id, source, url, allowed_hosts, format, title, artist, state, bytes_done, created_at) VALUES ('j', 'archive', 'https://archive.org/file', 'archive.org', 'mp3', 'Title', 'Artist', 'queued', 0, 1)")
            close()
        }
        helper.runMigrationsAndValidate(name, 5, true, AhoyDb.MIGRATION_4_5).apply {
            query("SELECT title, remote_id, isrc FROM download_job WHERE id = 'j'").use {
                it.moveToFirst()
                assertEquals("Title", it.getString(0))
                assertNull(it.getString(1))
                assertNull(it.getString(2))
            }
            close()
        }
        context.deleteDatabase(name)
    }

    @Test fun songsTakeTheRemoteIdOfTheDownloadThatMadeThemAtVersionSix() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-song-remote-test"
        context.deleteDatabase(name)
        helper.createDatabase(name, 5).apply {
            execSQL("INSERT INTO song (id, file_name, size, mtime, sha256, title, artist, album, duration_ms, format, added_at, state) VALUES ('s', 'a.m4a', 1, 1, 'h', 'T', 'A', '', 1, 'm4a', 1, 'present')")
            execSQL("INSERT INTO song (id, file_name, size, mtime, sha256, title, artist, album, duration_ms, format, added_at, state) VALUES ('local', 'b.mp3', 1, 1, 'h2', 'T', 'A', '', 1, 'mp3', 1, 'present')")
            execSQL("INSERT INTO download_job (id, source, url, allowed_hosts, format, title, artist, state, bytes_done, created_at, song_id, remote_id) VALUES ('j', 'spotify', '', '', 'm4a', 'T', 'A', 'done', 0, 1, 's', 'spotify:track:x')")
            close()
        }
        helper.runMigrationsAndValidate(name, 6, true, AhoyDb.MIGRATION_5_6).apply {
            query("SELECT id, remote_id FROM song ORDER BY id").use {
                it.moveToFirst(); assertEquals("local", it.getString(0)); assertNull(it.getString(1))
                it.moveToNext(); assertEquals("spotify:track:x", it.getString(1))
            }
            close()
        }
        context.deleteDatabase(name)
    }
}
