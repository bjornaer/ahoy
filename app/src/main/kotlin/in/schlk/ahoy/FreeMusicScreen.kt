package `in`.schlk.ahoy

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import `in`.schlk.ahoy.importer.free.FreeFile
import `in`.schlk.ahoy.importer.free.FreeMusicSource
import `in`.schlk.ahoy.importer.free.FreeTrack
import `in`.schlk.ahoy.importer.free.SourceId
import `in`.schlk.ahoy.importer.free.searchFreeMusic
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FreeMusicScreen(
    library: Library,
    sources: List<FreeMusicSource>,
    initialQuery: String,
    targetEntryId: String?,
    back: () -> Unit,
    openPlaylist: (String) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    var page by rememberSaveable { mutableStateOf(1) }
    var results by remember { mutableStateOf<List<FreeTrack>>(emptyList()) }
    var errors by remember { mutableStateOf<Map<SourceId, String>>(emptyMap()) }
    var files by remember { mutableStateOf<Map<String, List<FreeFile>>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf(ImportSettings.noticeNeeded(context, ImportService.FREE_MUSIC)) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val preview = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { preview.release() } }

    fun search(append: Boolean) {
        scope.launch {
            busy = true
            error = null
            try {
                val result = searchFreeMusic(sources, query.trim(), page)
                results = if (append) results + result.tracks else result.tracks
                errors = result.errors
            } catch (e: Exception) {
                error = e.message
            } finally {
                busy = false
            }
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingAction?.invoke()
        pendingAction = null
    }
    fun withNotification(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingAction = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }

    fun download(track: FreeTrack, file: FreeFile) = withNotification {
        scope.launch {
            downloading = track.remoteId
            error = null
            try {
                queueFreeDownload(context, library, track, file, targetEntryId)
                Toast.makeText(context, R.string.download_queued, Toast.LENGTH_SHORT).show()
                if (targetEntryId != null) back()
            } catch (e: Exception) {
                error = e.message
                Toast.makeText(context, e.message, Toast.LENGTH_LONG).show()
            } finally {
                downloading = null
            }
        }
    }

    fun downloadAlbum(track: FreeTrack, albumFiles: List<FreeFile>) = withNotification {
        scope.launch {
            downloading = track.remoteId
            error = null
            try {
                val entries = albumFiles.map { file ->
                    WantedTrack(
                        title = file.title ?: track.title,
                        artist = track.artist,
                        album = track.title,
                        durationMs = file.durationMs,
                        isrc = null,
                        source = track.source.name,
                        remoteId = track.remoteId,
                        pageUrl = track.pageUrl,
                    ) to null
                }
                val id = library.importPlaylist(track.title, entries, null)
                val entryIds = library.entriesNow(id).map { it.id }
                albumFiles.forEachIndexed { index, file ->
                    queueFreeDownload(context, library, track, file, entryIds.getOrNull(index))
                }
                Toast.makeText(context, resources.getString(R.string.album_download_queued, albumFiles.size), Toast.LENGTH_LONG).show()
                openPlaylist(id)
            } catch (e: Exception) {
                error = e.message
            } finally {
                downloading = null
            }
        }
    }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.free_music)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.search_free_music)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
            Button(
                enabled = query.isNotBlank() && !busy,
                onClick = { page = 1; files = emptyMap(); search(append = false) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            ) { Text(stringResource(R.string.search)) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            errors.forEach { (source, message) ->
                Text(
                    "${source.label()}: $message",
                    color = if (message.startsWith("Optional:")) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            LazyColumn(Modifier.fillMaxSize()) {
                items(results, key = { "${it.source}:${it.remoteId}" }) { track ->
                    val key = "${track.source}:${track.remoteId}"
                    LaunchedEffect(key) {
                        val source = sources.firstOrNull { it.id == track.source } ?: return@LaunchedEffect
                        val loaded = runCatching { source.files(track) }.getOrElse { emptyList() }
                        files = files + (key to loaded)
                    }
                    val trackFiles = files[key].orEmpty()
                    val first = trackFiles.firstOrNull()
                    ListItem(
                        colors = rowColors(),
                        overlineContent = { Text(track.source.label()) },
                        headlineContent = { Text(track.title, maxLines = 2) },
                        supportingContent = {
                            Column {
                                Text(listOfNotNull(
                                    track.artist.ifEmpty { null },
                                    (track.durationMs ?: first?.durationMs)?.let(::formatDuration),
                                    first?.format?.extension?.uppercase(),
                                    first?.sizeBytes?.let(::formatBytes),
                                ).joinToString(" · "))
                                track.licenceUrl?.let { Text(it, maxLines = 1) }
                                track.termsNote?.let { Text(it) }
                            }
                        },
                        trailingContent = {
                            Row {
                                val previewUrl = track.previewUrl ?: first?.url
                                if (previewUrl != null) {
                                    IconButton(onClick = {
                                        preview.stop()
                                        preview.setMediaItem(MediaItem.fromUri(previewUrl))
                                        preview.prepare()
                                        preview.play()
                                    }) { Icon(Icons.Default.PlayArrow, stringResource(R.string.preview)) }
                                }
                            }
                        },
                    )
                    if (track.downloadable && first != null) {
                        Row(Modifier.padding(horizontal = 16.dp)) {
                            OutlinedButton(
                                enabled = downloading == null,
                                onClick = { download(track, first) },
                                colors = onGradientButtonColors(),
                            ) { Text(stringResource(if (downloading == track.remoteId) R.string.downloading else R.string.download)) }
                            if (trackFiles.size > 1) {
                                OutlinedButton(
                                    enabled = downloading == null,
                                    onClick = { downloadAlbum(track, trackFiles) },
                                    colors = onGradientButtonColors(),
                                    modifier = Modifier.padding(start = 8.dp),
                                ) { Text(stringResource(R.string.download_album)) }
                            }
                        }
                    }
                }
                if (results.isNotEmpty()) item {
                    OutlinedButton(
                        enabled = !busy,
                        onClick = { page++; search(append = true) },
                        colors = onGradientButtonColors(),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) { Text(stringResource(R.string.load_more)) }
                }
            }
        }
    }

    if (notice) {
        StreamingNoticeDialog(onDone = {
            ImportSettings.markNoticeSeen(context, ImportService.FREE_MUSIC)
            notice = false
        })
    }
}

private fun SourceId.label() = when (this) {
    SourceId.INTERNET_ARCHIVE -> "Internet Archive"
    SourceId.JAMENDO -> "Jamendo"
}

private fun formatBytes(bytes: Long): String = "%.1f MB".format(bytes / 1_000_000.0)
