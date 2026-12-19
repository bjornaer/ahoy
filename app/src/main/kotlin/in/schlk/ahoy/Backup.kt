package `in`.schlk.ahoy

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import `in`.schlk.ahoy.library.AhoyDb
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.SongState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** A backup is a zip of the database and the covers (art/<song id>). Audio files and API keys are not in it. */
private const val DB_ENTRY = "ahoy.db"
private const val ART_PREFIX = "art/"
private const val BACKUP_NAME = "ahoy-backup-"

internal class BadBackupException(val messageId: Int) : Exception()

internal suspend fun writeBackup(context: Context, library: Library, out: OutputStream) = withContext(Dispatchers.IO) {
    val snapshot = File(context.cacheDir, "backup.db")
    try {
        library.snapshotTo(snapshot)
        ZipOutputStream(out).use { zip ->
            fun add(name: String, file: File) {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
            }
            add(DB_ENTRY, snapshot)
            File(context.filesDir, "art").listFiles().orEmpty().filter { it.isFile }.forEach { add(ART_PREFIX + it.name, it) }
        }
    } finally {
        snapshot.delete()
    }
}

/**
 * Replaces the library with the backup in [input]. The whole file is read and checked first, so a wrong or damaged
 * one throws [BadBackupException] with the current library untouched.
 */
internal suspend fun restoreBackup(context: Context, library: Library, input: InputStream, stopDownloads: suspend () -> Unit) = withContext(Dispatchers.IO) {
    val work = File(context.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
    try {
        val file = File(work, DB_ENTRY)
        val art = File(work, "art").apply { mkdirs() }
        ZipInputStream(input).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                val cover = entry.name.removePrefix(ART_PREFIX)
                val target = when {
                    entry.name == DB_ENTRY -> file
                    // A plain file name only: a crafted zip must not write outside this folder.
                    entry.name.startsWith(ART_PREFIX) && cover.isNotEmpty() && '/' !in cover && cover != ".." && cover != "." -> File(art, cover)
                    else -> null
                }
                target?.outputStream()?.use { zip.copyTo(it) }
            }
        }
        checkDatabase(file)
        val backup = AhoyDb.open(context, file.path) // brings an older version's backup up to date
        try {
            library.replaceWith(backup, beforeReplacing = stopDownloads)
        } finally {
            backup.close()
        }
        art.listFiles().orEmpty().forEach { runCatching { it.copyTo(artFile(context, it.name), overwrite = true) } }
        runCatching { library.refresh() } // the backup is in; a failed scan runs again at the next start
    } catch (e: IOException) { // ZipException too
        throw BadBackupException(R.string.backup_unreadable)
    } finally {
        work.deleteRecursively()
    }
}

/** Room would quietly replace a damaged file with an empty database, which would then wipe the library: check before it sees it. */
private fun checkDatabase(file: File) {
    if (!file.isFile) throw BadBackupException(R.string.backup_unreadable)
    val version = try {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) { throw BadBackupException(R.string.backup_unreadable) }.use { db ->
            fun text(sql: String) = db.rawQuery(sql, null).use { it.moveToFirst(); it.getString(0) }
            if (text("PRAGMA quick_check") != "ok") throw BadBackupException(R.string.backup_unreadable)
            text("SELECT (SELECT COUNT(*) FROM song) + (SELECT COUNT(*) FROM playlist_entry)") // an Ahoy database has these
            db.version
        }
    } catch (e: android.database.SQLException) {
        throw BadBackupException(R.string.backup_unreadable)
    }
    if (version > AhoyDb.VERSION) throw BadBackupException(R.string.backup_newer)
    if (version < 1) throw BadBackupException(R.string.backup_unreadable)
}

/** Saves a backup to the phone's Downloads folder; returns its file name. */
internal suspend fun saveBackup(context: Context, library: Library): String = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = BACKUP_NAME + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")) + ".zip"
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("No Downloads folder")
    try {
        writeBackup(context, library, resolver.openOutputStream(uri) ?: throw IOException("Cannot write to Downloads"))
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
    name
}

/**
 * The backups this install saved, with their sizes. Android shows an app only its own downloads, so backups
 * from before a reinstall, or copied from another phone, are not listed and deep clean leaves them alone.
 */
internal fun savedBackups(context: Context): Map<Uri, Long> = context.contentResolver.query(
    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.SIZE),
    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("$BACKUP_NAME%.zip"), null,
)?.use { cursor ->
    buildMap { while (cursor.moveToNext()) put(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0)), cursor.getLong(1)) }
}.orEmpty()

@Composable
internal fun BackupSection(library: Library) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen = it }

    /** Runs to the end even if the user leaves Settings; [failed] is shown for anything unexpected. */
    fun run(failed: Int, action: suspend () -> String) {
        scope.launch {
            busy = true
            message = withContext(NonCancellable) {
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BadBackupException) {
                    resources.getString(e.messageId)
                } catch (e: Exception) {
                    Log.w("AhoyBackup", e)
                    resources.getString(failed)
                }
            }
            busy = false
        }
    }

    Text(stringResource(R.string.backup_explained), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp))
    OutlinedButton(colors = onGradientButtonColors(), enabled = !busy, onClick = {
        run(R.string.backup_failed) { resources.getString(R.string.backup_saved, saveBackup(context, library)) }
    }) { Text(stringResource(R.string.backup_save)) }
    OutlinedButton(colors = onGradientButtonColors(), enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) {
        Text(stringResource(R.string.backup_restore))
    }
    (if (busy) stringResource(R.string.backup_working) else message)?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp))
    }

    chosen?.let { uri ->
        AlertDialog(
            onDismissRequest = { chosen = null },
            title = { Text(stringResource(R.string.backup_replace_title)) },
            text = { Text(stringResource(R.string.backup_replace_warning, displayName(context, uri).orEmpty())) },
            confirmButton = {
                TextButton(onClick = {
                    chosen = null
                    run(R.string.backup_restore_failed) {
                        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the backup")
                        restoreBackup(context, library, input) { DownloadWorker.cancelAll(context) }
                        val songs = library.songs.first()
                        resources.getString(R.string.backup_restored, songs.size, library.playlists.first().size, songs.count { it.state == SongState.MISSING })
                    }
                }) { Text(stringResource(R.string.backup_replace_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { chosen = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
