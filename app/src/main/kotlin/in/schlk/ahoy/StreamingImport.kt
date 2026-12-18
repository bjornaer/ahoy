package `in`.schlk.ahoy

import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.importer.streaming.CsvPlaylistProvider
import `in`.schlk.ahoy.importer.streaming.M3uPlaylistProvider
import `in`.schlk.ahoy.importer.streaming.PlaylistProvider
import `in`.schlk.ahoy.importer.streaming.ProviderId
import `in`.schlk.ahoy.importer.streaming.ProviderInput
import `in`.schlk.ahoy.importer.streaming.RemotePlaylist
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.importer.streaming.SpotifyExportProvider
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.Match
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class ImportStep { INPUT, PLAYLISTS, SUMMARY }

/** [included]: the user wants this track in the import; [accepted]: an uncertain match is good enough to link. */
private data class ImportTrack(val wanted: WantedTrack, val match: Match, val accepted: Boolean = false, val included: Boolean = true)
private data class PlaylistDraft(
    val remote: RemotePlaylist,
    val name: String,
    val tracks: List<ImportTrack>,
    val mergeInto: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StreamingImportScreen(
    service: ImportService,
    library: Library,
    back: () -> Unit,
    openPlaylist: (String) -> Unit,
    sharedLink: String? = null,
    onSharedLinkUsed: () -> Unit = {},
    urlProvider: PlaylistProvider? = null,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val existingPlaylists by library.playlists.collectAsStateWithLifecycle(emptyList())
    var step by remember { mutableStateOf(ImportStep.INPUT) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var link by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf<PlaylistProvider?>(null) }
    var playlists by remember { mutableStateOf<List<RemotePlaylist>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var drafts by remember { mutableStateOf<List<PlaylistDraft>>(emptyList()) }
    var notice by remember { mutableStateOf(ImportSettings.noticeNeeded(context, service)) }
    val withNotification = rememberNotificationGate()
    // Spotify and YouTube tracks without a local match get downloaded; playlist files only link what is already here.
    val downloadSource = when (service) {
        ImportService.SPOTIFY -> DownloadWorker.SOURCE_SPOTIFY
        ImportService.YOUTUBE -> DownloadWorker.SOURCE_YOUTUBE
        else -> null
    }
    // One pasted song: it lands in Songs with no playlist made for it.
    val standalone = downloadSource != null && drafts.size == 1 && drafts[0].tracks.size == 1

    fun goBack() {
        when (step) {
            ImportStep.SUMMARY -> step = ImportStep.PLAYLISTS
            ImportStep.PLAYLISTS -> step = ImportStep.INPUT
            ImportStep.INPUT -> back()
        }
    }
    BackHandler(enabled = step != ImportStep.INPUT, onBack = ::goBack)

    suspend fun loaded(input: ProviderInput, from: PlaylistProvider) {
        busy = true
        error = null
        errorDetail = null
        try {
            val found = from.listPlaylists(input)
            provider = from
            playlists = found
            selected = found.mapTo(mutableSetOf()) { it.remoteId }
            drafts = emptyList()
            step = ImportStep.PLAYLISTS
        } catch (e: Exception) {
            error = if (input is ProviderInput.Link) R.string.error_import_link else R.string.error_import_file
            errorDetail = e.message
        } finally {
            busy = false
        }
    }

    // A link shared from the Spotify or YouTube app: fill it in and load it, as if pasted and tapped.
    LaunchedEffect(sharedLink) {
        val shared = sharedLink ?: return@LaunchedEffect
        onSharedLinkUsed()
        link = shared
        step = ImportStep.INPUT
        if (notice) return@LaunchedEffect // the first-use notice comes first; the link waits in the field
        // The screen's scope: clearing the shared link restarts this effect, which would cancel the load.
        urlProvider?.let { scope.launch { loaded(ProviderInput.Link(shared), it) } }
    }
    val clipboard = LocalClipboard.current

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            val directory = File(context.cacheDir, "playlist-imports")
            try {
                val file = copyUriToDirectory(context, uri, directory, "playlist.import")
                try {
                    loaded(ProviderInput.ExportFile(file), fileProvider(file))
                } finally {
                    // The provider has parsed all selected metadata into memory; no export copy is kept.
                    file.delete()
                }
            } catch (_: Exception) {
                error = R.string.error_import_file
                busy = false
            }
        }
    }

    /**
     * Saves the playlists and queues a download for every track without a local song.
     * The queue owns the downloads from here, so leaving this screen does not stop them.
     */
    fun updateTracks(draftIndex: Int, change: (index: Int, track: ImportTrack) -> ImportTrack) {
        drafts = drafts.mapIndexed { i, draft ->
            if (i != draftIndex) draft else draft.copy(tracks = draft.tracks.mapIndexed(change))
        }
    }

    suspend fun finishImport(batches: Boolean = false) {
        busy = true
        error = null
        try {
            var firstPlaylist: String? = null
            var queued = 0
            // Leaving this screen must not stop a long list half way.
            withContext(NonCancellable) {
                for (draft in drafts) {
                    val tracks = draft.tracks.filter { it.included }.map { it.wanted to it.songId() }
                    if (tracks.isEmpty()) continue
                    if (standalone) {
                        if (tracks[0].second == null) {
                            queueStreamingDownload(library, downloadSource!!, tracks[0].first, entryId = null)
                            queued++
                        }
                        continue
                    }
                    val playlistId = library.importPlaylist(draft.name, tracks, draft.mergeInto)
                    if (firstPlaylist == null) firstPlaylist = playlistId
                    if (downloadSource == null) continue
                    // Merging appends, so this draft's entries are the last ones, in track order.
                    val entryIds = library.entriesNow(playlistId).takeLast(tracks.size).map { it.id }
                    tracks.forEachIndexed { index, (wanted, songId) ->
                        if (songId == null) {
                            queueStreamingDownload(library, downloadSource, wanted, entryIds[index], if (batches) batchState(queued) else "queued")
                            queued++
                        }
                    }
                }
                if (queued > 0) DownloadWorker.enqueue(context)
            }
            if (queued > 0) {
                val message = if (queued == 1) resources.getString(R.string.download_queued) else resources.getString(R.string.album_download_queued, queued)
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
            if (standalone) back() else firstPlaylist?.let(openPlaylist)
        } catch (e: LibraryException) {
            error = problemText(e.problem)
        } catch (_: Exception) {
            error = R.string.error_import_file
        } finally {
            busy = false
        }
    }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(when (service) {
                ImportService.FILE -> R.string.playlist_from_file
                ImportService.SPOTIFY -> R.string.spotify
                ImportService.YOUTUBE -> R.string.youtube
                ImportService.FREE_MUSIC -> R.string.free_music
            })) },
            navigationIcon = { IconButton(onClick = ::goBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            }
            errorDetail?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
            when (step) {
                ImportStep.INPUT -> Column(Modifier.padding(16.dp)) {
                    if (service != ImportService.FILE) {
                        OutlinedTextField(
                            value = link,
                            onValueChange = { link = it; error = null },
                            label = { Text(stringResource(R.string.paste_playlist_or_song_url)) },
                            singleLine = true,
                            trailingIcon = {
                                if (link.isEmpty()) TextButton(onClick = {
                                    scope.launch {
                                        clipboard.getClipEntry()?.clipData?.takeIf { it.itemCount > 0 }
                                            ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                            ?.let { link = sharedLinkFrom(it)?.url ?: it }
                                    }
                                }) { Text(stringResource(R.string.paste)) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            enabled = link.isNotBlank() && !busy,
                            onClick = {
                                if (urlProvider == null) error = R.string.error_import_link
                                else scope.launch { loaded(ProviderInput.Link(link.trim()), urlProvider) }
                            },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        ) { Text(stringResource(R.string.load_url)) }
                    }
                    if (service != ImportService.YOUTUBE) {
                        OutlinedButton(
                            enabled = !busy,
                            colors = onGradientButtonColors(),
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(if (service == ImportService.SPOTIFY) R.string.choose_spotify_export else R.string.choose_playlist_file)) }
                    }
                }
                ImportStep.PLAYLISTS -> LazyColumn(Modifier.fillMaxSize()) {
                    items(playlists, key = { it.remoteId }) { playlist ->
                        val checked = playlist.remoteId in selected
                        ListItem(
                            colors = rowColors(),
                            modifier = Modifier.clickable {
                                selected = if (checked) selected - playlist.remoteId else selected + playlist.remoteId
                            },
                            leadingContent = { Checkbox(checked, onCheckedChange = null) },
                            headlineContent = { Text(playlist.name, maxLines = 1) },
                            supportingContent = { Text(pluralText(playlist.trackCount)) },
                        )
                    }
                    if (playlists.isEmpty() && !busy) item { Text(stringResource(R.string.no_playlists_found), Modifier.padding(16.dp)) }
                    item {
                        Button(
                            enabled = selected.isNotEmpty() && !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        val songs = library.songs.first()
                                        drafts = withContext(Dispatchers.Default) {
                                            playlists.filter { it.remoteId in selected }.map { remote ->
                                                val remoteTracks = provider!!.readTracks(remote).toList()
                                                val tracks = remoteTracks.map { track ->
                                                    val wanted = track.wanted(provider!!.id)
                                                    ImportTrack(wanted, `in`.schlk.ahoy.library.matchTrack(wanted, songs))
                                                }
                                                PlaylistDraft(remote, library.suggestPlaylistName(remote.name), tracks)
                                            }
                                        }
                                        step = ImportStep.SUMMARY
                                    } catch (_: Exception) {
                                        error = R.string.error_import_file
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                        ) { Text(stringResource(R.string.match_songs)) }
                    }
                }
                ImportStep.SUMMARY -> LazyColumn(Modifier.weight(1f)) {
                    drafts.forEachIndexed { draftIndex, draft ->
                        item(key = "name-${draft.remote.remoteId}") {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                if (!standalone) OutlinedTextField(
                                    value = draft.name,
                                    onValueChange = { name ->
                                        drafts = drafts.mapIndexed { i, value -> if (i == draftIndex) value.copy(name = name, mergeInto = null) else value }
                                    },
                                    label = { Text(stringResource(R.string.playlist_name)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                val existing = existingPlaylists.firstOrNull { it.playlist.name.equals(draft.name.trim(), true) }
                                if (!standalone && existing != null) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = draft.mergeInto == existing.playlist.id,
                                            onCheckedChange = { checked ->
                                                drafts = drafts.mapIndexed { i, value ->
                                                    if (i == draftIndex) value.copy(mergeInto = if (checked) existing.playlist.id else null) else value
                                                }
                                            },
                                        )
                                        Text(stringResource(R.string.merge_into_existing))
                                    }
                                }
                                val matched = draft.tracks.count { it.match.status == Match.Status.MATCHED }
                                val uncertain = draft.tracks.count { it.match.status == Match.Status.UNCERTAIN }
                                val missing = draft.tracks.size - matched - uncertain
                                Text(stringResource(R.string.import_match_counts, matched, uncertain, missing), style = MaterialTheme.typography.titleSmall)
                                draft.remote.totalTracks?.let { total ->
                                    Text(
                                        stringResource(R.string.spotify_embed_cap, draft.tracks.size, total),
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                    // The two steps of the way round the cap, in order: export there, then pick the file here.
                                    Row {
                                        TextButton(onClick = { uriHandler.openUri("https://exportify.app/") }) { Text(stringResource(R.string.open_exportify)) }
                                        TextButton(onClick = { filePicker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_exportify_csv)) }
                                    }
                                }
                                if (!standalone) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        val chosen = draft.tracks.count { it.included }
                                        Text(stringResource(R.string.n_of_m_selected, chosen, draft.tracks.size), Modifier.weight(1f))
                                        TextButton(onClick = { updateTracks(draftIndex) { _, t -> t.copy(included = true) } }) { Text(stringResource(R.string.select_all)) }
                                        TextButton(onClick = { updateTracks(draftIndex) { _, t -> t.copy(included = false) } }) { Text(stringResource(R.string.select_none)) }
                                    }
                                }
                            }
                        }
                        itemsIndexed(draft.tracks, key = { index, _ -> "${draft.remote.remoteId}:$index" }) { trackIndex, track ->
                            val candidate = track.match.song
                            ListItem(
                                colors = rowColors(),
                                modifier = if (standalone) Modifier else Modifier.clickable {
                                    updateTracks(draftIndex) { j, t -> if (j == trackIndex) t.copy(included = !t.included) else t }
                                },
                                leadingContent = if (standalone) null else ({ Checkbox(track.included, onCheckedChange = null) }),
                                trailingContent = if (track.match.status != Match.Status.UNCERTAIN) null else ({
                                    Switch(
                                        checked = track.accepted,
                                        onCheckedChange = { accepted -> updateTracks(draftIndex) { j, t -> if (j == trackIndex) t.copy(accepted = accepted) else t } },
                                        modifier = Modifier.semantics { contentDescription = resources.getString(R.string.use_this_match) },
                                    )
                                }),
                                headlineContent = { Text("${track.wanted.artist} - ${track.wanted.title}", maxLines = 2) },
                                supportingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        MatchIcon(track.match.status, downloads = downloadSource != null)
                                        Text(when (track.match.status) {
                                            Match.Status.MATCHED -> stringResource(R.string.matched_to, candidate?.let { "${it.artist} - ${it.title}" }.orEmpty())
                                            Match.Status.UNCERTAIN -> stringResource(R.string.uncertain_use, candidate?.let { "${it.artist} - ${it.title} (${formatDuration(it.durationMs)})" }.orEmpty())
                                            Match.Status.MISSING -> stringResource(if (downloadSource != null) R.string.missing_will_download else R.string.missing)
                                        })
                                    }
                                },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
            if (step == ImportStep.SUMMARY) {
                val toDownload = if (downloadSource == null) 0 else drafts.sumOf { draft -> draft.tracks.count { it.included && it.songId() == null } }
                if (toDownload > BATCH_SIZE) Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                    OutlinedButton(
                        enabled = !busy,
                        colors = onGradientButtonColors(),
                        onClick = { withNotification { scope.launch { finishImport(batches = true) } } },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.download_in_batches)) }
                    Text(stringResource(R.string.batches_explained, BATCH_SIZE, NextBatchWorker.WAIT_MINUTES), style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    enabled = drafts.any { draft -> draft.tracks.any { it.included } } && !busy,
                    onClick = { withNotification { scope.launch { finishImport() } } },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) { Text(stringResource(if (downloadSource != null) R.string.download else R.string.create_playlists)) }
            }
        }
    }

    if (notice) {
        StreamingNoticeDialog(onDone = {
            ImportSettings.markNoticeSeen(context, service)
            notice = false
        })
    }
}

@Composable
fun StreamingNoticeDialog(onDone: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.streaming_import_notice_title)) },
        text = { Text(stringResource(R.string.streaming_import_notice)) },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.got_it)) } },
    )
}

private fun fileProvider(file: File): PlaylistProvider = when (file.extension.lowercase()) {
    "csv" -> CsvPlaylistProvider()
    "m3u", "m3u8" -> M3uPlaylistProvider()
    "json", "zip" -> SpotifyExportProvider()
    else -> throw IllegalArgumentException("Unsupported playlist export")
}

/** The local song this track links to: a match, or an uncertain one the user ticked. */
private fun ImportTrack.songId() = when (match.status) {
    Match.Status.MATCHED -> match.song?.id
    Match.Status.UNCERTAIN -> if (accepted) match.song?.id else null
    Match.Status.MISSING -> null
}

internal fun RemoteTrack.wanted(provider: ProviderId): WantedTrack {
    // An Exportify CSV is a file, but its rows are Spotify tracks: marking them SPOTIFY lets playlists
    // download them later (Download all missing, the entry menu), as with a pasted Spotify link.
    val spotifyTrack = remoteId?.startsWith("spotify:track:") == true
    return WantedTrack(
        title = title,
        artist = artists.joinToString(", "),
        album = album,
        durationMs = durationMs,
        isrc = isrc,
        source = if (spotifyTrack) ProviderId.SPOTIFY.name else provider.name,
        remoteId = remoteId,
        pageUrl = pageUrl ?: remoteId?.takeIf { spotifyTrack }?.replace("spotify:track:", "https://open.spotify.com/track/"),
    )
}

@Composable
private fun pluralText(count: Int?): String = if (count == null) "" else pluralStringResource(R.plurals.n_songs, count, count)

/** Scannable at a glance: already here, needs a look, or will be downloaded (or left unlinked for playlist files). */
@Composable
private fun MatchIcon(status: Match.Status, downloads: Boolean) {
    val modifier = Modifier.padding(end = 6.dp).size(16.dp)
    when (status) {
        Match.Status.MATCHED -> Icon(Icons.Default.Check, null, modifier, tint = MaterialTheme.colorScheme.primary)
        Match.Status.UNCERTAIN -> Icon(Icons.Default.Warning, null, modifier, tint = MaterialTheme.colorScheme.tertiary)
        Match.Status.MISSING -> if (downloads) Icon(painterResource(R.drawable.ic_download), null, modifier)
            else Icon(Icons.Default.Close, null, modifier, tint = MaterialTheme.colorScheme.error)
    }
}
