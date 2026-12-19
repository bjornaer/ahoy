package `in`.schlk.ahoy

import android.content.Context
import android.os.StatFs
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import `in`.schlk.ahoy.importer.streaming.YouTubeEngine
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Bytes Ahoy holds, by kind, and the phone's storage it sits on. */
internal data class StorageUse(
    val songs: Long,
    val trash: Long,
    /** App, database, covers, yt-dlp, caches, playlists and leftovers. */
    val other: Long,
    /** What [deepClean] would delete: the trash, backups, partial downloads, caches and covers of songs that are gone. */
    val cleanable: Long,
    val phoneTotal: Long,
    val phoneFree: Long,
    /** Backup files in Downloads, which [deepClean] deletes too. */
    val backups: Int,
) {
    val ahoy get() = songs + trash + other
}

private fun File.size(): Long = walkBottomUp().filter { it.isFile }.sumOf { it.length() }

/** Covers in files/art whose song is no longer in the library at all (trashed songs keep theirs until purged). */
private suspend fun orphanCovers(context: Context, library: Library): List<File> {
    val art = File(context.filesDir, "art").listFiles().orEmpty().toList()
    if (art.isEmpty()) return emptyList()
    val known = library.songs(art.map { it.name }).mapTo(HashSet()) { it.id }
    return art.filter { it.name !in known }
}

internal suspend fun measureStorage(context: Context, library: Library): StorageUse = withContext(Dispatchers.IO) {
    val root = library.root
    val songs = root.songs.size()
    val trash = root.trash.size()
    val media = root.dir.size() - songs - trash
    val apk = File(context.applicationInfo.sourceDir).length()
    // dataDir covers files (covers), databases, no_backup (yt-dlp and Python) and cache.
    val backups = savedBackups(context)
    val other = media + apk + context.dataDir.size() + backups.values.sum()
    val cleanable = backups.values.sum() + trash + root.incoming.size() + context.cacheDir.size() + orphanCovers(context, library).sumOf { it.length() }
    val stat = StatFs(context.filesDir.path)
    StorageUse(songs, trash, other, cleanable, stat.totalBytes, stat.availableBytes, backups.size)
}

/**
 * Frees what Ahoy can rebuild or no longer needs. Songs, playlists and settings stay; the trash is emptied for good
 * and the backups in Downloads are deleted.
 * Partial downloads are kept while a download runs, so it can resume.
 */
internal suspend fun deepClean(context: Context, library: Library): Long = withContext(Dispatchers.IO) {
    val before = measureStorage(context, library).ahoy
    library.purgeExpiredTrash(keepMs = 0)
    // Files in .trash that no trashed song points to (a crash mid-purge) have nothing left to restore.
    library.root.trash.listFiles()?.forEach { it.deleteRecursively() }
    if (library.activeDownloadCount.first() == 0) library.root.incoming.listFiles()?.forEach { it.deleteRecursively() }
    library.clearFinishedDownloads()
    orphanCovers(context, library).forEach { it.delete() }
    context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    runCatching { YouTubeEngine.clearCache(context) }
    savedBackups(context).keys.forEach { context.contentResolver.delete(it, null, null) }
    (before - measureStorage(context, library).ahoy).coerceAtLeast(0)
}

/** "Ahoy uses 312 MB · 40 GB free of 128 GB", a bar of Ahoy's share, and Deep clean. */
@Composable
internal fun StorageSection(library: Library) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var use by remember { mutableStateOf<StorageUse?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var cleaning by remember { mutableStateOf(false) }
    LaunchedEffect(refresh) { use = measureStorage(context, library) }
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    Column(Modifier.padding(horizontal = 12.dp)) {
        val current = use
        if (current == null) {
            Text(stringResource(R.string.checking))
        } else {
            Text(stringResource(R.string.storage_used, size(current.ahoy), size(current.phoneFree), size(current.phoneTotal)))
            // The bar shows Ahoy's share of the whole phone; most libraries are a sliver, so it never drops below a pixel.
            LinearProgressIndicator(
                progress = { (current.ahoy.toFloat() / current.phoneTotal).coerceIn(0.005f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
            Text(
                stringResource(R.string.storage_breakdown, size(current.songs), size(current.trash), size(current.other)),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    OutlinedButton(colors = onGradientButtonColors(), enabled = !cleaning && use != null, onClick = {
        // Measured again: a backup may have been saved since.
        scope.launch { use = measureStorage(context, library); confirming = true }
    }) {
        Text(stringResource(if (cleaning) R.string.cleaning else R.string.deep_clean))
    }
    Text(
        stringResource(R.string.storage_why_not_compress),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 12.dp),
    )
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.deep_clean)) },
            text = {
                Column {
                    Text(stringResource(R.string.deep_clean_explained, size(use?.cleanable ?: 0)))
                    val backups = use?.backups ?: 0
                    if (backups > 0) Text(
                        pluralStringResource(R.plurals.deep_clean_backups, backups, backups),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    scope.launch {
                        cleaning = true
                        val freed = deepClean(context, library)
                        Toast.makeText(context, resources.getString(R.string.deep_clean_done, size(freed)), Toast.LENGTH_LONG).show()
                        cleaning = false
                        refresh++
                    }
                }) { Text(stringResource(R.string.deep_clean_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
