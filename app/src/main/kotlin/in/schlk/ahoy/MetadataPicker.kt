package `in`.schlk.ahoy

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Distinct, non-blank [found] values that differ from [current], best first, at most [limit]. */
internal fun fieldChoices(current: String, found: List<String>, limit: Int = 3): List<String> =
    found.map { it.trim() }
        .filter { it.isNotEmpty() && !it.equals(current.trim(), ignoreCase = true) }
        .distinctBy { it.lowercase() }
        .take(limit)

private const val COVER_CHOICES = 4

/**
 * Looks the song up on the metadata providers and lets the user pick title, artist, album and cover
 * one by one. Nothing changes until Save; "Current" keeps what the song has. Like download enrichment,
 * this edits the library's entry and the cover file, never the audio file itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MetadataPickerDialog(
    library: Library,
    song: Song,
    onDone: () -> Unit,
    onSaved: (undo: suspend () -> Unit) -> Unit,
    // Set when walking through several songs: "3 of 12" in the title, and a Skip that moves on without saving.
    progress: Pair<Int, Int>? = null,
    onSkip: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saveFailed = stringResource(R.string.error_FILE_OPERATION_FAILED)
    var queryTitle by remember { mutableStateOf(searchTitle(song.title)) }
    var queryArtist by remember { mutableStateOf(song.artist) }
    var searching by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<MetadataCandidate>?>(null) }
    var covers by remember { mutableStateOf<List<File>>(emptyList()) }
    var title by remember { mutableStateOf(song.title) }
    var artist by remember { mutableStateOf(song.artist) }
    var album by remember { mutableStateOf(song.album) }
    var cover by remember { mutableStateOf<File?>(null) } // null keeps the current cover
    var saving by remember { mutableStateOf(false) }
    val currentCover = remember { artFile(context, song.id).takeIf { it.isFile } }
    val previewDir = remember { File(context.cacheDir, "art-preview/${song.id}") }
    DisposableEffect(Unit) { onDispose { previewDir.deleteRecursively() } }

    fun search() = scope.launch {
        searching = true
        cover = null
        val found = findMetadataCandidates(context, queryTitle.trim(), queryArtist.trim(), song.isrc)
        candidates = found
        covers = withContext(Dispatchers.IO) {
            previewDir.deleteRecursively()
            previewDir.mkdirs()
            found.mapNotNull { c -> c.artUrl?.let { it to c.artHosts } }
                .distinctBy { it.first }
                .take(COVER_CHOICES)
                .mapIndexedNotNull { index, (url, hosts) ->
                    // A provider listing a cover that isn't there (404, not an image) just drops out.
                    File(previewDir, "$index").takeIf { runCatching { fetchArtwork(url, hosts, it) }.getOrDefault(false) }
                }
        }
        searching = false
    }
    LaunchedEffect(Unit) { search() }

    val changed = title != song.title || artist != song.artist || album != song.album || cover != null
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(topBar = {
                TopAppBar(
                    colors = barColors(),
                    title = {
                        Text(progress?.let { (n, of) -> stringResource(R.string.find_details_progress, n, of) } ?: stringResource(R.string.find_details))
                    },
                    navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.Default.Close, stringResource(R.string.cancel)) } },
                    actions = {
                        if (onSkip != null) TextButton(enabled = !saving, onClick = onSkip) { Text(stringResource(R.string.skip)) }
                        TextButton(enabled = changed && !saving, onClick = {
                            scope.launch {
                                saving = true
                                try {
                                    val target = artFile(context, song.id)
                                    // Covers are ~20-40 KB, so the old one is simply kept in memory for the undo.
                                    val oldCover = if (cover == null) null else withContext(Dispatchers.IO) { target.takeIf { it.isFile }?.readBytes() }
                                    // Cover before metadata: the metadata write is what tells the play queue to refresh.
                                    cover?.let { chosen -> withContext(Dispatchers.IO) { chosen.copyTo(target, overwrite = true) } }
                                    library.updateSongMetadata(song.id, title, artist, album)
                                    val coverChanged = cover != null
                                    onSaved {
                                        if (coverChanged) withContext(Dispatchers.IO) {
                                            if (oldCover != null) target.writeBytes(oldCover) else target.delete()
                                        }
                                        library.setSongMetadata(song.id, song.title, song.artist, song.album)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Toast.makeText(context, e.message ?: saveFailed, Toast.LENGTH_LONG).show()
                                } finally {
                                    saving = false
                                }
                            }
                        }) { Text(stringResource(R.string.save)) }
                    },
                )
            }) { padding ->
                LazyColumn(Modifier.padding(padding).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            OutlinedTextField(queryTitle, { queryTitle = it }, label = { Text(stringResource(R.string.field_title)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(queryArtist, { queryArtist = it }, label = { Text(stringResource(R.string.field_artist)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            Button(enabled = !searching && queryTitle.isNotBlank(), onClick = { search() }, modifier = Modifier.padding(vertical = 8.dp)) {
                                Text(stringResource(R.string.search))
                            }
                        }
                    }
                    if (searching) item {
                        Column {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.searching_details_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        }
                    }
                    val found = candidates.orEmpty()
                    if (candidates != null && !searching && found.none { it.title.isNotBlank() } && covers.isEmpty()) {
                        item { Text(stringResource(R.string.no_details_found), Modifier.padding(16.dp)) }
                    }
                    item { FieldChoice(R.string.field_title, song.title, found.map { it.title to it.provider }, title) { title = it } }
                    item { FieldChoice(R.string.field_artist, song.artist, found.map { it.artist to it.provider }, artist) { artist = it } }
                    item { FieldChoice(R.string.field_album, song.album, found.map { it.album to it.provider }, album) { album = it } }
                    item {
                        Text(stringResource(R.string.field_cover), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 16.dp, top = 12.dp))
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CoverChoice(currentCover, selected = cover == null, label = stringResource(R.string.current_value)) { cover = null }
                            covers.forEach { file -> CoverChoice(file, selected = cover == file, label = null) { cover = file } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldChoice(label: Int, current: String, found: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val providers = found.associate { (value, provider) -> value.trim().lowercase() to provider }
    val options = listOf(current) + fieldChoices(current, found.map { it.first })
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        options.forEachIndexed { index, value ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = value == selected, onClick = null)
                Column(Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp)) {
                    Text(value.ifEmpty { "—" })
                    Text(
                        if (index == 0) stringResource(R.string.current_value) else providers[value.lowercase()].orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverChoice(file: File?, selected: Boolean, label: String?, onClick: () -> Unit) {
    val bitmap = remember(file) { file?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }
    val shape = RoundedCornerShape(8.dp)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(96.dp).clip(shape)
                .border(if (selected) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outline), shape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(stringResource(R.string.no_cover), style = MaterialTheme.typography.bodySmall)
        }
        label?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
