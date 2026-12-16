package `in`.schlk.ahoy

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.library.EntryWithSong
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.importer.streaming.Acquired
import `in`.schlk.ahoy.importer.streaming.AudioAcquirer
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.importer.streaming.SpotifyAudioAcquirer
import `in`.schlk.ahoy.importer.streaming.YouTubeAudioAcquirer
import `in`.schlk.ahoy.library.PlaylistSummary
import `in`.schlk.ahoy.library.Provenance
import `in`.schlk.ahoy.library.SongState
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
    spotifyAcquirer: SpotifyAudioAcquirer,
    youtubeAcquirer: YouTubeAudioAcquirer,
    searchFreeMusic: (entryId: String, query: String) -> Unit,
) {
    val context = LocalContext.current
    val fileError = stringResource(R.string.error_FILE_OPERATION_FAILED)
    val playlists by library.playlists.collectAsStateWithLifecycle(emptyList())
    val name = playlists.firstOrNull { it.playlist.id == playlistId }?.playlist?.name.orEmpty()
    val stored by remember(playlistId) { library.entries(playlistId) }.collectAsStateWithLifecycle(emptyList())
    val downloadJobs by library.downloads.collectAsStateWithLifecycle(emptyList())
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

    var downloadingEntry by remember { mutableStateOf<String?>(null) }
    var pendingDownload by remember { mutableStateOf<Pair<EntryWithSong, AudioAcquirer>?>(null) }

    fun downloadRemote(row: EntryWithSong, acquirer: AudioAcquirer) {
        scope.launch {
            downloadingEntry = row.entry.id
            try {
                val remote = RemoteTrack(
                    title = row.entry.wantedTitle.orEmpty(),
                    artists = row.entry.wantedArtist.orEmpty().split(", ").filter { it.isNotBlank() },
                    album = row.entry.wantedAlbum,
                    durationMs = row.entry.wantedDurationMs,
                    isrc = row.entry.wantedIsrc,
                    remoteId = row.entry.wantedRemoteId,
                    pageUrl = row.entry.wantedPageUrl,
                )
                when (val result = acquirer.acquire(remote, library.root.incoming)) {
                    is Acquired.Saved -> {
                        val song = library.ingest(result.file, Provenance(
                            source = acquirer.id.name.lowercase(),
                            sourceUrl = row.entry.wantedPageUrl,
                            licenceUrl = null,
                            credit = row.entry.wantedArtist,
                        ))
                        library.assignSong(row.entry.id, song.id)
                        enrichDownloadedSong(context, library, song.id, remote.title, remote.artists.joinToString(", "), remote.isrc)
                        Toast.makeText(context, R.string.song_added, Toast.LENGTH_SHORT).show()
                    }
                    is Acquired.Unavailable -> Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: fileError, Toast.LENGTH_LONG).show()
            } finally {
                downloadingEntry = null
            }
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingDownload?.let { (row, acquirer) -> downloadRemote(row, acquirer) }
        pendingDownload = null
    }

    fun requestRemoteDownload(row: EntryWithSong, acquirer: AudioAcquirer) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingDownload = row to acquirer
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            downloadRemote(row, acquirer)
        }
    }

    fun playFrom(row: EntryWithSong?) {
        val playable = rows.filter { it.playable() }
        if (playable.isEmpty()) return
        play(playable.map { it.song!!.id }, row?.let { playable.indexOf(it) }?.coerceAtLeast(0) ?: 0)
    }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(name, maxLines = 1) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            actions = { IconButton(onClick = { playFrom(null) }) { Icon(Icons.Default.PlayArrow, stringResource(R.string.play_all)) } },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), state = listState) {
            if (rows.isEmpty()) item { Text(stringResource(R.string.empty_playlist), Modifier.padding(24.dp)) }
            items(rows, key = { it.entry.id }) { row ->
                ReorderableItem(reorder, key = row.entry.id) { dragging ->
                    val song = row.song
                    val missing = !row.playable()
                    val jobError = downloadJobs.lastOrNull { it.entryId == row.entry.id && it.state == "failed" }?.error
                    val jobActive = downloadJobs.any { it.entryId == row.entry.id && it.state in setOf("queued", "running") }
                    var entryMenu by remember(row.entry.id) { mutableStateOf(false) }
                    Surface(color = if (dragging) MaterialTheme.colorScheme.surface else Color.Transparent, shadowElevation = if (dragging) 6.dp else 0.dp) {
                        Column {
                            ListItem(
                                colors = rowColors(),
                                modifier = Modifier.clickable(enabled = row.playable()) { playFrom(row) }.let { if (missing) it.alpha(0.5f) else it },
                                leadingContent = {
                                    IconButton(
                                        onClick = {},
                                        modifier = Modifier.draggableHandle(onDragStopped = {
                                            scope.launch { library.reorder(playlistId, rows.map { it.entry.id }) }
                                        }),
                                    ) { Icon(Icons.Default.Menu, stringResource(R.string.reorder)) }
                                },
                                headlineContent = { Text(song?.title ?: row.entry.wantedTitle.orEmpty(), maxLines = 1) },
                                supportingContent = {
                                    val artist = (song?.artist ?: row.entry.wantedArtist).orEmpty().ifEmpty { stringResource(R.string.unknown_artist) }
                                    Text(when {
                                        jobError != null -> jobError
                                        downloadingEntry == row.entry.id || jobActive -> stringResource(R.string.downloading)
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
                                                        enabled = downloadingEntry == null,
                                                        onClick = { entryMenu = false; requestRemoteDownload(row, spotifyAcquirer) },
                                                    )
                                                }
                                                if (row.entry.wantedSource == "YOUTUBE" && !row.entry.wantedRemoteId.isNullOrEmpty()) {
                                                    DropdownMenuItem(
                                                        text = { Text(stringResource(R.string.download_from_youtube)) },
                                                        enabled = downloadingEntry == null,
                                                        onClick = { entryMenu = false; requestRemoteDownload(row, youtubeAcquirer) },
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
                                                    scope.launch { library.removeEntries(playlistId, listOf(row.entry.id)) }
                                                })
                                            }
                                        }
                                    } else {
                                        IconButton(onClick = { scope.launch { library.removeEntries(playlistId, listOf(row.entry.id)) } }) {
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
