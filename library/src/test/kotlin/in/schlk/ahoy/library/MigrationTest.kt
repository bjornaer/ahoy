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
}
