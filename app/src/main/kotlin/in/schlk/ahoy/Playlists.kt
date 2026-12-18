package `in`.schlk.ahoy

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Card
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.platform.LocalResources
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.library.EntryWithSong
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.PlaylistSummary
import `in`.schlk.ahoy.library.SongState
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private fun playlistProblem(p: LibraryException.Problem) =
    if (p == LibraryException.Problem.NAME_TAKEN) R.string.error_playlist_taken else problemText(p)

/** A song row in a playlist plays only if it has a file to open. */
private fun EntryWithSong.playable() = song?.state == SongState.PRESENT

/** Name prompt for new and renamed playlists; [submit] throws LibraryException to show an error. */
@Composable
fun PlaylistNameDialog(title: Int, initial: String, confirm: Int, submit: suspend (String) -> Unit, onDone: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = { Text(stringResource(R.string.name)) },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(stringResource(it)) } },
            )
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    try {
                        submit(name); onDone()
                    } catch (e: LibraryException) {
                        error = playlistProblem(e.problem)
                    }
                }
            }) { Text(stringResource(confirm)) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Pick a playlist (or make one) for [songIds]. [onDone] gets the playlist name, or null if cancelled. */
@Composable
fun AddToPlaylistDialog(library: Library, songIds: List<String>, onDone: (String?) -> Unit) {
    val playlists by library.playlists.collectAsStateWithLifecycle(emptyList())
    var creating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (creating) {
        PlaylistNameDialog(R.string.new_playlist, "", R.string.create, submit = { name ->
            library.addToPlaylist(library.createPlaylist(name), songIds)
            onDone(name.trim())
        }, onDone = { creating = false })
        return
    }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(stringResource(R.string.add_to_playlist)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.new_playlist)) },
                        leadingContent = { Icon(Icons.Default.Add, null) },
                        modifier = Modifier.clickable { creating = true },
                    )
                }
                items(playlists, key = { it.playlist.id }) { summary ->
                    ListItem(
                        headlineContent = { Text(summary.playlist.name, maxLines = 1) },
                        supportingContent = { Text(pluralStringResource(R.plurals.n_songs, summary.count, summary.count)) },
                        modifier = Modifier.clickable {
                            scope.launch {
                                library.addToPlaylist(summary.playlist.id, songIds)
                                onDone(summary.playlist.name)
                            }
                        },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDone(null) }) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistsScreen(library: Library, open: (String) -> Unit) {
    val playlists by library.playlists.collectAsStateWithLifecycle(emptyList())
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<PlaylistSummary?>(null) }
    var deleting by remember { mutableStateOf<PlaylistSummary?>(null) }
    val scope = rememberCoroutineScope()
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.playlists)) },
            actions = { IconButton(onClick = { creating = true }) { Icon(Icons.Default.Add, stringResource(R.string.new_playlist)) } },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            if (playlists.isEmpty()) item { Text(stringResource(R.string.empty_playlists), Modifier.padding(24.dp)) }
            items(playlists, key = { it.playlist.id }) { summary ->
                var menu by remember { mutableStateOf(false) }
                ListItem(
                    colors = rowColors(),
                    leadingContent = {
                        PlaylistMosaic(library, summary.playlist.id, summary.count, Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)), name = summary.playlist.name)
                    },
                    headlineContent = { Text(summary.playlist.name, maxLines = 1) },
                    supportingContent = { Text(pluralStringResource(R.plurals.n_songs, summary.count, summary.count)) },
                    trailingContent = {
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { menu = false; renaming = summary })
                                DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { menu = false; deleting = summary })
                            }
                        }
                    },
                    modifier = Modifier.clickable { open(summary.playlist.id) },
                )
            }
        }
    }
    if (creating) {
        PlaylistNameDialog(R.string.new_playlist, "", R.string.create, submit = { library.createPlaylist(it) }, onDone = { creating = false })
    }
    renaming?.let { s ->
        PlaylistNameDialog(R.string.rename, s.playlist.name, R.string.rename, submit = { library.renamePlaylist(s.playlist.id, it) }, onDone = { renaming = null })
    }
    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            text = { Text(stringResource(R.string.delete_playlist_confirm, s.playlist.name)) },
            confirmButton = {
                TextButton(onClick = { deleting = null; scope.launch { library.deletePlaylist(s.playlist.id) } }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistScreen(
    library: Library,
    playlistId: String,
    play: (ids: List<String>, index: Int) -> Unit,
    back: () -> Unit,
    addFromComputer: () -> Unit,
    searchFreeMusic: (entryId: String, query: String) -> Unit,
) {
    val context = LocalContext.current
    val notificationGate = rememberNotificationGate()
    var playlistMenu by remember { mutableStateOf(false) }
    val playlists by library.playlists.collectAsStateWithLifecycle(emptyList())
    val name = playlists.firstOrNull { it.playlist.id == playlistId }?.playlist?.name.orEmpty()
    val stored by remember(playlistId) { library.entries(playlistId) }.collectAsStateWithLifecycle(emptyList())
    val downloadJobs by remember(playlistId) { library.entryDownloadStates(playlistId) }.collectAsStateWithLifecycle(emptyList())
    // Local copy so a drag moves rows instantly; the database catches up on drop and re-emits the same order.
    var rows by remember(stored) { mutableStateOf(stored) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val reorder = rememberReorderableLazyListState(listState) { from, to ->
        rows = rows.toMutableList().apply { add(to.index, removeAt(from.index)) }
    }
    var pendingEntry by remember { mutableStateOf<EntryWithSong?>(null) }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pendingEntry
        pendingEntry = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val file = copyUriToDirectory(context, uri, library.root.incoming, "phone-audio")
                val song = library.ingest(file, null)
                library.assignSong(target.entry.id, song.id)
                Toast.makeText(context, R.string.song_added, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(context, R.string.error_FILE_OPERATION_FAILED, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val withNotification = rememberNotificationGate()

    /** Queues (or retries) one entry's download. Call DownloadWorker.enqueue once after the batch. */
    suspend fun downloadEntry(row: EntryWithSong, source: String, state: String = "queued") {
            val failed = downloadJobs.lastOrNull { it.entryId == row.entry.id && it.state == "failed" }?.let { library.downloadJob(it.id) }
            if (failed != null) {
                library.upsert(failed.requeued(state))
            } else {
                val entry = row.entry
                val wanted = WantedTrack(
                    title = entry.wantedTitle.orEmpty(),
                    artist = entry.wantedArtist.orEmpty(),
                    album = entry.wantedAlbum,
                    durationMs = entry.wantedDurationMs,
                    isrc = entry.wantedIsrc,
                    source = entry.wantedSource,
                    remoteId = entry.wantedRemoteId,
                    pageUrl = entry.wantedPageUrl,
                )
                queueStreamingDownload(library, source, wanted, entry.id, state)
            }
    }

    // Runs in the download queue, so it keeps going after the user leaves this playlist.
    fun queueEntryDownload(row: EntryWithSong, source: String) = withNotification {
        scope.launch { downloadEntry(row, source); DownloadWorker.enqueue(context) }
    }

    // Only entries that came from Spotify or YouTube know where to download from; file imports can't.
    fun EntryWithSong.downloadSource(): String? = when {
        playable() || entry.wantedRemoteId.isNullOrEmpty() -> null
        downloadJobs.any { it.entryId == entry.id && it.state in ACTIVE_STATES } -> null
        entry.wantedSource == "SPOTIFY" -> DownloadWorker.SOURCE_SPOTIFY
        entry.wantedSource == "YOUTUBE" -> DownloadWorker.SOURCE_YOUTUBE
        else -> null
    }
    val downloadable = rows.filter { it.downloadSource() != null }

    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current
    fun removeEntry(row: EntryWithSong) = scope.launch {
        library.removeEntries(playlistId, listOf(row.entry.id))
        val title = row.song?.title ?: row.entry.wantedTitle.orEmpty()
        if (snackbar.showSnackbar(resources.getString(R.string.removed_from_playlist, title), resources.getString(R.string.undo)) == SnackbarResult.ActionPerformed) {
            library.restoreEntry(row.entry)
        }
    }

    fun downloadAllMissing(batches: Boolean = false) = withNotification {
        scope.launch {
            // Leaving the playlist must not stop a long list half way. The list is fixed first: it shrinks as songs are queued.
            val count = withContext(NonCancellable) {
                val wanted = downloadable.mapNotNull { row -> row.downloadSource()?.let { row to it } }
                wanted.forEachIndexed { index, (row, source) -> downloadEntry(row, source, if (batches) batchState(index) else "queued") }
                DownloadWorker.enqueue(context)
                wanted.size
            }
            val message = if (count == 1) resources.getString(R.string.download_queued) else resources.getString(R.string.album_download_queued, count)
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun playFrom(row: EntryWithSong?) {
        val playable = rows.filter { it.playable() }
        if (playable.isEmpty()) return
        play(playable.map { it.song!!.id }, row?.let { playable.indexOf(it) }?.coerceAtLeast(0) ?: 0)
    }

    Scaffold(containerColor = Color.Transparent, snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(name, maxLines = 1) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            actions = {
                IconButton(onClick = { playFrom(null) }) { Icon(Icons.Default.PlayArrow, stringResource(R.string.play_all)) }
                Box {
                    IconButton(onClick = { playlistMenu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                    DropdownMenu(expanded = playlistMenu, onDismissRequest = { playlistMenu = false }) {
                        if (downloadable.isNotEmpty()) DropdownMenuItem(
                            text = { Text(pluralStringResource(R.plurals.download_n_missing, downloadable.size, downloadable.size)) },
                            onClick = { playlistMenu = false; downloadAllMissing() },
                        )
                        DropdownMenuItem(text = { Text(stringResource(R.string.find_missing_covers)) }, onClick = {
                            playlistMenu = false
                            notificationGate {
                                CoverWorker.enqueue(context, playlistId)
                                Toast.makeText(context, R.string.covers_queued, Toast.LENGTH_SHORT).show()
                            }
                        })
                    }
                }
            },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), state = listState) {
            if (rows.isEmpty()) item { Text(stringResource(R.string.empty_playlist), Modifier.padding(24.dp)) }
            // Missing songs that Ahoy knows where to fetch from: said up front, not only in the ⋮ menu.
            if (downloadable.isNotEmpty()) item(key = "missing") {
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(pluralStringResource(R.plurals.n_missing_songs, downloadable.size, downloadable.size), Modifier.weight(1f))
                        TextButton(onClick = { downloadAllMissing() }) { Text(stringResource(R.string.download)) }
                    }
                    if (downloadable.size > BATCH_SIZE) TextButton(onClick = { downloadAllMissing(batches = true) }, Modifier.align(Alignment.End).padding(end = 8.dp)) {
                        Text(stringResource(R.string.download_in_batches))
                    }
                }
            }
            items(rows, key = { it.entry.id }) { row ->
                ReorderableItem(reorder, key = row.entry.id) { dragging ->
                    val song = row.song
                    val missing = !row.playable()
                    val jobError = downloadJobs.lastOrNull { it.entryId == row.entry.id && it.state == "failed" }?.error
                    val jobActive = downloadJobs.any { it.entryId == row.entry.id && it.state in ACTIVE_STATES }
                    var entryMenu by remember(row.entry.id) { mutableStateOf(false) }
                    Surface(color = if (dragging) MaterialTheme.colorScheme.surface else Color.Transparent, shadowElevation = if (dragging) 6.dp else 0.dp) {
                        Column {
                            ListItem(
                                colors = rowColors(),
                                modifier = Modifier.clickable(enabled = row.playable()) { playFrom(row) }.let { if (missing) it.alpha(0.5f) else it },
                                leadingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = {},
                                            modifier = Modifier.draggableHandle(onDragStopped = {
                                                scope.launch { library.reorder(playlistId, rows.map { it.entry.id }) }
                                            }),
                                        ) { Icon(Icons.Default.Menu, stringResource(R.string.reorder)) }
                                        // A missing entry has no file, so it gets the empty tile.
                                        CoverImage(song?.let { coverFile(context, it.id) }, maxPx = 120, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)), label = (song?.artist ?: row.entry.wantedArtist).orEmpty().ifEmpty { song?.title ?: row.entry.wantedTitle })
                                    }
                                },
                                headlineContent = { Text(song?.title ?: row.entry.wantedTitle.orEmpty(), maxLines = 1) },
                                supportingContent = {
                                    val artist = (song?.artist ?: row.entry.wantedArtist).orEmpty().ifEmpty { stringResource(R.string.unknown_artist) }
                                    Text(when {
                                        jobActive -> stringResource(R.string.downloading)
                                        jobError != null -> readableDownloadError(jobError)
                                        missing -> "${stringResource(R.string.missing)} · $artist"
                                        else -> "$artist · ${formatDuration(song!!.durationMs)}"
                                    }, maxLines = 1)
                                },
                                trailingContent = {
                                    if (missing) {
                                        Box {
                                            IconButton(onClick = { entryMenu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                                            DropdownMenu(expanded = entryMenu, onDismissRequest = { entryMenu = false }) {
                                                if (row.entry.wantedSource == "SPOTIFY" && !row.entry.wantedRemoteId.isNullOrEmpty()) {
                                                    DropdownMenuItem(
                                                        text = { Text(stringResource(R.string.download_from_spotify)) },
                                                        enabled = !jobActive,
                                                        onClick = { entryMenu = false; queueEntryDownload(row, DownloadWorker.SOURCE_SPOTIFY) },
                                                    )
                                                }
                                                if (row.entry.wantedSource == "YOUTUBE" && !row.entry.wantedRemoteId.isNullOrEmpty()) {
                                                    DropdownMenuItem(
                                                        text = { Text(stringResource(R.string.download_from_youtube)) },
                                                        enabled = !jobActive,
                                                        onClick = { entryMenu = false; queueEntryDownload(row, DownloadWorker.SOURCE_YOUTUBE) },
                                                    )
                                                }
                                                DropdownMenuItem(text = { Text(stringResource(R.string.add_from_this_phone)) }, onClick = {
                                                    entryMenu = false
                                                    pendingEntry = row
                                                    audioPicker.launch(arrayOf("audio/*"))
                                                })
                                                DropdownMenuItem(text = { Text(stringResource(R.string.add_from_computer)) }, onClick = { entryMenu = false; addFromComputer() })
                                                DropdownMenuItem(text = { Text(stringResource(R.string.search_free_music)) }, onClick = {
                                                    entryMenu = false
                                                    val artist = (song?.artist ?: row.entry.wantedArtist).orEmpty()
                                                    val title = (song?.title ?: row.entry.wantedTitle).orEmpty()
                                                    searchFreeMusic(row.entry.id, "$artist $title".trim())
                                                })
                                                DropdownMenuItem(text = { Text(stringResource(R.string.remove_from_playlist)) }, onClick = {
                                                    entryMenu = false
                                                    removeEntry(row)
                                                })
                                            }
                                        }
                                    } else {
                                        IconButton(onClick = { removeEntry(row) }) {
                                            Icon(Icons.Default.Close, stringResource(R.string.remove_from_playlist))
                                        }
                                    }
                                },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}
