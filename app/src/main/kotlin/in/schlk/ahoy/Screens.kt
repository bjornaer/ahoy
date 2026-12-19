package `in`.schlk.ahoy

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Button
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.importer.streaming.SecretStore
import `in`.schlk.ahoy.importer.streaming.YouTubeEngine
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.Song
import `in`.schlk.ahoy.library.SongState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SortBy(val label: Int, val order: Comparator<Song>) {
    TITLE(R.string.sort_title, compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }),
    ARTIST(R.string.sort_artist, compareBy<Song, String>(String.CASE_INSENSITIVE_ORDER) { it.artist }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }),
    ADDED(R.string.sort_added, compareByDescending { it.addedAt }),
    LENGTH(R.string.sort_length, compareBy { it.durationMs }),
}

fun problemText(p: LibraryException.Problem) = when (p) {
    LibraryException.Problem.EMPTY_NAME -> R.string.error_EMPTY_NAME
    LibraryException.Problem.BAD_CHARACTERS -> R.string.error_BAD_CHARACTERS
    LibraryException.Problem.NAME_TOO_LONG -> R.string.error_NAME_TOO_LONG
    LibraryException.Problem.NAME_TAKEN -> R.string.error_NAME_TAKEN
    LibraryException.Problem.NOT_FOUND -> R.string.error_NOT_FOUND
    LibraryException.Problem.FILE_OPERATION_FAILED -> R.string.error_FILE_OPERATION_FAILED
}

fun formatDuration(ms: Long): String = (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SongsScreen(
    library: Library,
    play: (ids: List<String>, index: Int) -> Unit,
    openSettings: () -> Unit,
    openImport: () -> Unit,
    openStreaming: (ImportService) -> Unit,
    openFreeMusic: () -> Unit,
    openDuplicates: () -> Unit,
    openPlaylist: (String) -> Unit,
) {
    val songs by library.songs.collectAsStateWithLifecycle(emptyList())
    val playlists by library.playlists.collectAsStateWithLifecycle(emptyList())
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(SortBy.TITLE) }
    var sortMenu by remember { mutableStateOf(false) }
    var importMenu by remember { mutableStateOf(false) }
    // Recounted whenever the library changes; the banner only shows when there is something to review.
    val duplicateCount by produceState(0, songs) { value = library.duplicates().size }
    var refreshing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Song?>(null) }
    var details by remember { mutableStateOf<Song?>(null) }
    var pickingDetails by remember { mutableStateOf<Song?>(null) }
    // Songs being walked through Find details one after another, and how far along.
    var fixing by remember { mutableStateOf<List<String>>(emptyList()) }
    var fixingAt by remember { mutableIntStateOf(0) }
    val withoutArtist = remember(songs) { songs.filter { it.artist.isBlank() && it.state == SongState.PRESENT }.map { it.id } }
    var adding by remember { mutableStateOf<List<String>?>(null) }
    var confirmDelete by remember { mutableStateOf<Pair<List<String>, List<String>>?>(null) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val res = LocalResources.current

    // One search box for both: playlists whose name matches are listed above the songs.
    val shownPlaylists = remember(playlists, query) {
        val q = query.trim()
        if (q.isEmpty()) emptyList() else playlists.filter { it.playlist.name.contains(q, true) }
    }
    val shown = remember(songs, query, sort) {
        val q = query.trim()
        songs.filter { q.isEmpty() || it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true) }
            .sortedWith(sort.order)
    }
    BackHandler(enabled = selected.isNotEmpty()) { selected = emptyList() }

    fun trash(ids: List<String>) = scope.launch {
        val done = mutableListOf<String>()
        for (id in ids) {
            try {
                library.trash(id); done += id
            } catch (e: LibraryException) {
                snackbar.showSnackbar(res.getString(problemText(e.problem)))
            }
        }
        if (done.isNotEmpty() && snackbar.showSnackbar(res.getString(R.string.deleted), res.getString(R.string.undo)) == SnackbarResult.ActionPerformed) {
            for (id in done) runCatching { library.restore(id) }
        }
    }

    // Spec: deleting names the playlists that use the songs first.
    fun askTrash(ids: List<String>) = scope.launch {
        selected = emptyList()
        val used = ids.flatMap { library.playlistNamesUsing(it) }.distinct()
        if (used.isEmpty()) trash(ids) else confirmDelete = ids to used
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            if (selected.isNotEmpty()) {
                TopAppBar(
                    colors = barColors(),
                    title = { Text(pluralStringResource(R.plurals.n_selected, selected.size, selected.size)) },
                    navigationIcon = {
                        IconButton(onClick = { selected = emptyList() }) { Icon(Icons.Default.Close, stringResource(R.string.clear_selection)) }
                    },
                    actions = {
                        // Selects what the search shows, so "search, select all, delete" clears a batch in three taps.
                        if (selected.size < shown.size) TextButton(onClick = { selected = shown.map { it.id } }) { Text(stringResource(R.string.select_all)) }
                        IconButton(onClick = { adding = selected; selected = emptyList() }) { Icon(Icons.Default.Add, stringResource(R.string.add_to_playlist)) }
                        IconButton(onClick = { askTrash(selected) }) { Icon(Icons.Default.Delete, stringResource(R.string.delete)) }
                    },
                )
            } else {
                TopAppBar(
                    colors = barColors(),
                    title = { Text(stringResource(R.string.songs)) },
                    actions = {
                        Box {
                            IconButton(onClick = { sortMenu = true }) { Icon(painterResource(R.drawable.ic_sort), stringResource(R.string.sort_by, stringResource(sort.label))) }
                            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                                SortBy.entries.forEach {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(it.label)) },
                                        trailingIcon = if (it == sort) ({ Icon(Icons.Default.Check, null) }) else null,
                                        onClick = { sort = it; sortMenu = false },
                                    )
                                }
                            }
                        }
                        IconButton(onClick = openSettings) { Icon(Icons.Default.Settings, stringResource(R.string.settings)) }
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            // Hidden while selecting: the selection bar has its own actions, and the button would cover rows.
            if (selected.isEmpty()) Box {
                ExtendedFloatingActionButton(
                    onClick = { importMenu = true },
                    icon = { Icon(Icons.Default.Add, null) },
                    text = { Text(stringResource(R.string.import_ellipsis)) },
                )
                DropdownMenu(expanded = importMenu, onDismissRequest = { importMenu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.from_computer)) }, onClick = { importMenu = false; openImport() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.playlist_from_file)) }, onClick = { importMenu = false; openStreaming(ImportService.FILE) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.spotify)) }, onClick = { importMenu = false; openStreaming(ImportService.SPOTIFY) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.youtube)) }, onClick = { importMenu = false; openStreaming(ImportService.YOUTUBE) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.free_music)) }, onClick = { importMenu = false; openFreeMusic() })
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            UpdateBanner(Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            // Things to look at, as one row of small chips rather than a stack of cards above the list.
            if (duplicateCount > 0 || withoutArtist.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (withoutArtist.isNotEmpty()) AssistChip(
                        onClick = { fixing = withoutArtist; fixingAt = 0 },
                        label = { Text(pluralStringResource(R.plurals.n_without_artist, withoutArtist.size, withoutArtist.size)) },
                    )
                    if (duplicateCount > 0) AssistChip(onClick = openDuplicates, label = { Text(pluralStringResource(R.plurals.n_duplicates, duplicateCount, duplicateCount)) })
                }
            }
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = { scope.launch { refreshing = true; library.refresh(); refreshing = false } },
                modifier = Modifier.fillMaxSize(),
            ) {
                // Bottom padding keeps the last row clear of the Import button.
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (songs.isEmpty()) item { Text(stringResource(R.string.empty_library), Modifier.padding(24.dp)) }
                    if (shownPlaylists.isNotEmpty()) {
                        item(key = "playlists-header") { SearchHeader(R.string.playlists) }
                        items(shownPlaylists, key = { "playlist-" + it.playlist.id }) { summary ->
                            ListItem(
                                colors = rowColors(),
                                modifier = Modifier.clickable { openPlaylist(summary.playlist.id) },
                                leadingContent = {
                                    PlaylistMosaic(library, summary.playlist.id, summary.count, Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)), name = summary.playlist.name)
                                },
                                headlineContent = { Text(summary.playlist.name, maxLines = 1) },
                                supportingContent = { Text(pluralStringResource(R.plurals.n_songs, summary.count, summary.count)) },
                            )
                        }
                        if (shown.isNotEmpty()) item(key = "songs-header") { SearchHeader(R.string.songs) }
                    }
                    itemsIndexed(shown, key = { _, song -> song.id }) { index, song ->
                        val isSelected = song.id in selected
                        fun toggle() { selected = if (isSelected) selected - song.id else selected + song.id }
                        SongRow(
                            song,
                            selecting = selected.isNotEmpty(),
                            isSelected = isSelected,
                            onClick = { if (selected.isNotEmpty()) toggle() else play(shown.map { it.id }, index) },
                            onLongClick = { toggle() },
                            onAdd = { adding = listOf(song.id) },
                            onDetails = { details = song },
                            onRename = { renaming = song },
                            onDelete = { askTrash(listOf(song.id)) },
                        )
                    }
                }
            }
        }
    }

    renaming?.let { song -> RenameDialog(library, song, onDone = { renaming = null }) }
    details?.let { song -> SongDetailsDialog(song, onFindDetails = { details = null; pickingDetails = song }, onDone = { details = null }) }
    pickingDetails?.let { song ->
        MetadataPickerDialog(library, song, onDone = { pickingDetails = null }, onSaved = { undo ->
            pickingDetails = null
            scope.launch {
                val result = snackbar.showSnackbar(res.getString(R.string.details_saved), res.getString(R.string.undo), duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) undo()
            }
        })
    }
    // Looked up live so a song deleted meanwhile is skipped; key() gives each song a fresh picker.
    val fixIndex = (fixingAt until fixing.size).firstOrNull { i -> songs.any { it.id == fixing[i] } }
    fixIndex?.let { i -> songs.first { it.id == fixing[i] } }.let { song ->
        song?.let {
            fun next() { fixingAt = fixIndex!! + 1; if (fixingAt >= fixing.size) fixing = emptyList() }
            key(it.id) {
                MetadataPickerDialog(
                    library, it,
                    progress = fixIndex!! + 1 to fixing.size,
                    onSkip = ::next,
                    onDone = { fixing = emptyList() },
                    onSaved = { undo ->
                        next()
                        scope.launch {
                            val result = snackbar.showSnackbar(res.getString(R.string.details_saved), res.getString(R.string.undo), duration = SnackbarDuration.Short)
                            if (result == SnackbarResult.ActionPerformed) undo()
                        }
                    },
                )
            }
        }
    }
    adding?.let { ids ->
        AddToPlaylistDialog(library, ids, onDone = { name ->
            adding = null
            if (name != null) scope.launch { snackbar.showSnackbar(res.getString(R.string.added_to, name)) }
        })
    }
    confirmDelete?.let { (ids, playlists) ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            text = { Text(stringResource(R.string.delete_songs_used_in, playlists.joinToString())) },
            confirmButton = { TextButton(onClick = { confirmDelete = null; trash(ids) }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SearchHeader(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongRow(
    song: Song,
    selecting: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onAdd: () -> Unit,
    onDetails: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val missing = song.state == SongState.MISSING
    ListItem(
        colors = rowColors(),
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick).let { if (missing) it.alpha(0.5f) else it },
        leadingContent = {
            if (selecting) Checkbox(checked = isSelected, onCheckedChange = { onClick() })
            // The cover opens the song's details (and from there Find details); the rest of the row plays.
            else CoverImage(
                coverFile(LocalContext.current, song.id), maxPx = 144,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).clickable(onClickLabel = stringResource(R.string.details), onClick = onDetails),
                label = song.artist.ifEmpty { song.title },
            )
        },
        headlineContent = { Text(song.title, maxLines = 1) },
        supportingContent = {
            val artist = song.artist.ifEmpty { stringResource(R.string.unknown_artist) }
            Text(if (missing) "${stringResource(R.string.missing)} · $artist" else "$artist · ${formatDuration(song.durationMs)}", maxLines = 1)
        },
        trailingContent = if (selecting) null else ({
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.details)) }, onClick = { menu = false; onDetails() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.add_to_playlist)) }, onClick = { menu = false; onAdd() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { menu = false; onDelete() })
                }
            }
        }),
    )
}

@Composable
private fun RenameDialog(library: Library, song: Song, onDone: () -> Unit) {
    val ext = song.fileName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var name by remember { mutableStateOf(song.fileName.removeSuffix(ext)) }
    var alsoTitle by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.rename)) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    singleLine = true,
                    suffix = { Text(ext) },
                    isError = error != null,
                    supportingText = error?.let { { Text(stringResource(it)) } },
                )
                // WAV titles come from the file name and can't be written (step 1), so the option is hidden there.
                if (song.format != "wav") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = alsoTitle, onCheckedChange = { alsoTitle = it })
                        Text(stringResource(R.string.also_title))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    try {
                        library.rename(song.id, name, alsoTitle && song.format != "wav")
                        onDone()
                    } catch (e: LibraryException) {
                        error = problemText(e.problem)
                    }
                }
            }) { Text(stringResource(R.string.rename)) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(library: Library, themeId: String, onTheme: (String) -> Unit, back: () -> Unit, openTrash: () -> Unit, openCredits: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val notificationGate = rememberNotificationGate()
    var scanning by remember { mutableStateOf(false) }
    var showNotices by remember { mutableStateOf(false) }
    val secrets = remember { SecretStore(context, "jamendo_credentials") }
    var jamendoClientId by remember { mutableStateOf(secrets.get("client_id").orEmpty()) }
    var allowMobileData by remember { mutableStateOf(ImportSettings.allowMobileData(context)) }
    var retryInBatches by remember { mutableStateOf(ImportSettings.retryInBatches(context)) }
    val metadataSecrets = remember { SecretStore(context, "metadata_credentials") }
    var audioDbKey by remember { mutableStateOf(metadataSecrets.get("audiodb_api_key").orEmpty()) }
    var lastFmKey by remember { mutableStateOf(metadataSecrets.get("lastfm_api_key").orEmpty()) }
    // Asking yt-dlp starts Python for a second or two, so the version fills in after the screen shows.
    var engineVersion by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        engineVersion = withContext(Dispatchers.IO) { runCatching { YouTubeEngine.version(context) }.getOrDefault("?") }
    }
    var updatingEngine by remember { mutableStateOf(false) }
    var checkingUpdate by remember { mutableStateOf(false) }
    // Everything starts folded and one section opens at a time, so the page is a short list however much it holds.
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    @Composable
    fun Section(title: Int, summary: Int, content: @Composable ColumnScope.() -> Unit) =
        SettingsSection(title, summary, expanded = open == title, onToggle = { open = if (open == title) null else title }, content)
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.settings)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            actions = { LanguageButton() },
        )
    }) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.app_version, AppUpdate.installedVersion(context)),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 12.dp).weight(1f),
                )
                TextButton(enabled = !checkingUpdate, onClick = {
                    scope.launch {
                        checkingUpdate = true
                        val message = when (AppUpdate.check(context, force = true)) {
                            AppUpdate.Checked.NEWER -> null // the banner below says it
                            AppUpdate.Checked.UP_TO_DATE -> R.string.update_none
                            AppUpdate.Checked.DEV_BUILD -> R.string.update_dev_build
                            AppUpdate.Checked.FAILED -> R.string.update_check_failed
                        }
                        message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                        checkingUpdate = false
                    }
                }) { Text(stringResource(if (checkingUpdate) R.string.checking else R.string.check_for_updates)) }
            }
            UpdateBanner()
            Section(R.string.section_appearance, R.string.theme) {
                ThemePicker(themeId, onTheme)
            }
            Section(R.string.section_library, R.string.summary_library) {
                OutlinedButton(colors = onGradientButtonColors(), enabled = !scanning, onClick = { scope.launch { scanning = true; library.refresh(); scanning = false } }) {
                    Text(stringResource(R.string.rescan))
                }
                OutlinedButton(onClick = {
                    notificationGate {
                        CoverWorker.enqueue(context, playlistId = null)
                        Toast.makeText(context, R.string.covers_queued, Toast.LENGTH_SHORT).show()
                    }
                }, colors = onGradientButtonColors()) { Text(stringResource(R.string.find_missing_covers)) }
                OutlinedButton(colors = onGradientButtonColors(), onClick = {
                    scope.launch {
                        library.rebuildPlaylistFiles()
                        Toast.makeText(context, R.string.rebuilt_playlists, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.rebuild_playlists)) }
                OutlinedButton(onClick = openTrash, colors = onGradientButtonColors()) { Text(stringResource(R.string.trash)) }
            }
            Section(R.string.section_backup, R.string.summary_backup) {
                BackupSection(library)
            }
            Section(R.string.section_storage, R.string.summary_storage) {
                StorageSection(library)
            }
            Section(R.string.section_downloads, R.string.summary_downloads) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = allowMobileData, onCheckedChange = {
                        allowMobileData = it
                        ImportSettings.setAllowMobileData(context, it)
                    })
                    Text(stringResource(R.string.allow_mobile_data))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = retryInBatches, onCheckedChange = {
                        retryInBatches = it
                        ImportSettings.setRetryInBatches(context, it)
                    })
                    Column {
                        Text(stringResource(R.string.retry_in_batches))
                        Text(stringResource(R.string.batches_explained, BATCH_SIZE, NextBatchWorker.WAIT_MINUTES), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text(
                    stringResource(R.string.youtube_engine_version, engineVersion ?: stringResource(R.string.checking)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                OutlinedButton(colors = onGradientButtonColors(), enabled = !updatingEngine, onClick = {
                    scope.launch {
                        updatingEngine = true
                        val (installed, message) = updateYouTubeEngine(context)
                        if (installed != null) engineVersion = installed
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        updatingEngine = false
                    }
                }) { Text(stringResource(if (updatingEngine) R.string.updating else R.string.update_youtube_engine)) }
            }
            Section(R.string.section_keys, R.string.summary_keys) {
                Text(stringResource(R.string.optional_provider_hint), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp))
                SecretField(jamendoClientId, onChange = { jamendoClientId = it }, label = R.string.jamendo_client_id)
                TextButton(onClick = { uriHandler.openUri("https://devportal.jamendo.com/") }) { Text(stringResource(R.string.get_jamendo_client_id)) }
                SecretField(audioDbKey, onChange = { audioDbKey = it }, label = R.string.audiodb_api_key)
                TextButton(onClick = { uriHandler.openUri("https://www.theaudiodb.com/api.php") }) { Text(stringResource(R.string.get_audiodb_key)) }
                SecretField(lastFmKey, onChange = { lastFmKey = it }, label = R.string.lastfm_api_key)
                TextButton(onClick = { uriHandler.openUri("https://www.last.fm/api/account/create") }) { Text(stringResource(R.string.get_lastfm_key)) }
                Button(onClick = {
                    fun SecretStore.keep(key: String, value: String) = if (value.isBlank()) clear(key) else put(key, value.trim())
                    secrets.keep("client_id", jamendoClientId)
                    metadataSecrets.keep("audiodb_api_key", audioDbKey)
                    metadataSecrets.keep("lastfm_api_key", lastFmKey)
                    Toast.makeText(context, R.string.credentials_saved, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.save_keys)) }
            }
            Section(R.string.section_about, R.string.summary_about) {
                OutlinedButton(onClick = openCredits, colors = onGradientButtonColors()) { Text(stringResource(R.string.credits)) }
                OutlinedButton(onClick = { showNotices = true }, colors = onGradientButtonColors()) {
                    Text(stringResource(R.string.show_streaming_notices))
                }
                Text(stringResource(R.string.uninstall_warning), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
            }
        }
    }
    if (showNotices) {
        StreamingNoticeDialog(onDone = {
            ImportSettings.resetNotices(context)
            showNotices = false
        })
    }
}

/** A title with a line on what is inside; tapping it shows or hides [content]. */
@Composable
private fun SettingsSection(title: Int, summary: Int, expanded: Boolean, onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column {
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(stringResource(summary), style = MaterialTheme.typography.bodyMedium)
            }
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null, tint = MaterialTheme.colorScheme.primary)
        }
        if (expanded) Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

/** A key or client ID: hidden by default, with an eye button to check what was pasted. */
@Composable
private fun SecretField(value: String, onChange: (String) -> Unit, label: Int) {
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    painterResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                    stringResource(if (visible) R.string.hide_key else R.string.show_key),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(library: Library, back: () -> Unit) {
    val trashed by library.trashed.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.trash)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding())) {
            if (trashed.isEmpty()) item { Text(stringResource(R.string.trash_empty), Modifier.padding(24.dp)) }
            items(trashed, key = { it.id }) { song ->
                ListItem(
                    colors = rowColors(),
                    headlineContent = { Text(song.title, maxLines = 1) },
                    supportingContent = { Text(song.trashedName ?: song.fileName, maxLines = 1) },
                    trailingContent = {
                        OutlinedButton(onClick = { scope.launch { runCatching { library.restore(song.id) } } }, colors = onGradientButtonColors()) { Text(stringResource(R.string.restore)) }
                    },
                )
            }
        }
    }
}
