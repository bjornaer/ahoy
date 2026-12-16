package `in`.schlk.ahoy

import android.util.Log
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.importer.streaming.Acquired
import `in`.schlk.ahoy.importer.streaming.CsvPlaylistProvider
import `in`.schlk.ahoy.importer.streaming.M3uPlaylistProvider
import `in`.schlk.ahoy.importer.streaming.PlaylistProvider
import `in`.schlk.ahoy.importer.streaming.ProviderId
import `in`.schlk.ahoy.importer.streaming.ProviderInput
import `in`.schlk.ahoy.importer.streaming.RemotePlaylist
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.importer.streaming.SpotifyExportProvider
import `in`.schlk.ahoy.importer.streaming.SpotifyAudioAcquirer
import `in`.schlk.ahoy.importer.streaming.YouTubeAudioAcquirer
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.Match
import `in`.schlk.ahoy.library.Provenance
import `in`.schlk.ahoy.library.WantedTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private enum class ImportStep { INPUT, PLAYLISTS, SUMMARY }

private data class ImportTrack(val wanted: WantedTrack, val match: Match, val accepted: Boolean = false)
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
    urlProvider: PlaylistProvider? = null,
    youtubeAcquirer: YouTubeAudioAcquirer? = null,
    spotifyAcquirer: SpotifyAudioAcquirer? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val existingPlaylists by library.playlists.collectAsStateWithLifecycle(emptyList())
    var step by remember { mutableStateOf(ImportStep.INPUT) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf<String?>(null) }
    var link by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf<PlaylistProvider?>(null) }
    var playlists by remember { mutableStateOf<List<RemotePlaylist>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var drafts by remember { mutableStateOf<List<PlaylistDraft>>(emptyList()) }
    var notice by remember { mutableStateOf(ImportSettings.noticeNeeded(context, service)) }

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
            downloadProgress?.let { Text(it, modifier = Modifier.padding(16.dp)) }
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
                                                PlaylistDraft(remote, remote.name, tracks)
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
                ImportStep.SUMMARY -> LazyColumn(Modifier.fillMaxSize()) {
                    val standalone = drafts.size == 1 && drafts[0].tracks.size == 1 && when (service) {
                        ImportService.YOUTUBE -> youtubeAcquirer != null
                        ImportService.SPOTIFY -> spotifyAcquirer != null
                        else -> false
                    }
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
                            }
                        }
                        itemsIndexed(draft.tracks, key = { index, _ -> "${draft.remote.remoteId}:$index" }) { trackIndex, track ->
                            val candidate = track.match.song
                            ListItem(
                                colors = rowColors(),
                                modifier = if (track.match.status == Match.Status.UNCERTAIN) Modifier.clickable {
                                    drafts = drafts.mapIndexed { i, value ->
                                        if (i != draftIndex) value else value.copy(tracks = value.tracks.mapIndexed { j, item ->
                                            if (j == trackIndex) item.copy(accepted = !item.accepted) else item
                                        })
                                    }
                                } else Modifier,
                                leadingContent = if (track.match.status == Match.Status.UNCERTAIN) ({ Checkbox(track.accepted, onCheckedChange = null) }) else null,
                                headlineContent = { Text("${track.wanted.artist} - ${track.wanted.title}", maxLines = 2) },
                                supportingContent = {
                                    Text(when (track.match.status) {
                                        Match.Status.MATCHED -> stringResource(R.string.matched_to, candidate?.let { "${it.artist} - ${it.title}" }.orEmpty())
                                        Match.Status.UNCERTAIN -> stringResource(R.string.uncertain_use, candidate?.let { "${it.artist} - ${it.title} (${formatDuration(it.durationMs)})" }.orEmpty())
                                        Match.Status.MISSING -> stringResource(R.string.missing)
                                    })
                                },
                            )
                            HorizontalDivider()
                        }
                    }
                    item {
                        Button(
                            enabled = drafts.isNotEmpty() && !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        var firstId: String? = null
                                        val directAcquirer = when (service) {
                                            ImportService.YOUTUBE -> youtubeAcquirer
                                            ImportService.SPOTIFY -> spotifyAcquirer
                                            else -> null
                                        }
                                        val directDownload = directAcquirer != null
                                        val total = if (directDownload) drafts.sumOf { draft -> draft.tracks.count { it.match.status == Match.Status.MISSING || (it.match.status == Match.Status.UNCERTAIN && !it.accepted) } } else 0
                                        var processed = 0
                                        var downloaded = 0
                                        var failed = 0
                                        var lastFailure = ""
                                        val failureMessages = mutableMapOf<WantedTrack, String>()
                                        val standalone = directDownload && drafts.size == 1 && drafts[0].tracks.size == 1
                                        for (draft in drafts) {
                                            val tracks = draft.tracks.map { track ->
                                                var songId = when (track.match.status) {
                                                    Match.Status.MATCHED -> track.match.song?.id
                                                    Match.Status.UNCERTAIN -> if (track.accepted) track.match.song?.id else null
                                                    Match.Status.MISSING -> null
                                                }
                                                if (directDownload && songId == null) {
                                                    processed++
                                                    downloadProgress = resources.getString(R.string.download_progress, processed, total)
                                                    try {
                                                        when (val result = directAcquirer!!.acquire(track.wanted.remoteForDownload(), library.root.incoming)) {
                                                            is Acquired.Saved -> {
                                                                val song = library.ingest(result.file, Provenance(
                                                                    source = service.name.lowercase(),
                                                                    sourceUrl = track.wanted.pageUrl,
                                                                    licenceUrl = null,
                                                                    credit = track.wanted.artist,
                                                                ))
                                                                enrichDownloadedSong(context, library, song.id, track.wanted.title, track.wanted.artist, track.wanted.isrc)
                                                                songId = song.id
                                                                downloaded++
                                                            }
                                                            is Acquired.Unavailable -> {
                                                                failed++
                                                                lastFailure = result.message
                                                                failureMessages[track.wanted] = result.message
                                                            }
                                                        }
                                                    } catch (e: Exception) {
                                                        failed++
                                                        lastFailure = e.message.orEmpty()
                                                        failureMessages[track.wanted] = lastFailure
                                                    }
                                                }
                                                track.wanted to songId
                                            }
                                            if (!standalone) {
                                                val id = library.importPlaylist(draft.name, tracks, draft.mergeInto)
                                                if (firstId == null) firstId = id
                                                if (directDownload && failureMessages.isNotEmpty()) {
                                                    val entryIds = library.entriesNow(id).map { it.id }
                                                    draft.tracks.forEachIndexed { index, track ->
                                                        failureMessages[track.wanted]?.let { message ->
                                                            library.upsert(DownloadJob(
                                                                id = UUID.randomUUID().toString(),
                                                                source = service.name.lowercase(),
                                                                url = track.wanted.pageUrl.orEmpty(),
                                                                allowedHosts = "",
                                                                format = "m4a",
                                                                title = track.wanted.title,
                                                                artist = track.wanted.artist,
                                                                album = track.wanted.album,
                                                                durationMs = track.wanted.durationMs,
                                                                pageUrl = track.wanted.pageUrl,
                                                                credit = track.wanted.artist,
                                                                entryId = entryIds.getOrNull(index),
                                                                state = "failed",
                                                                error = message,
                                                                createdAt = System.currentTimeMillis(),
                                                            ))
                                                        }
                                                    }
                                                }
                                        }
                                        }
                                        if (directDownload) {
                                            library.duplicates() // duplicate review lives on Songs, not in a standalone playlist
                                            if (lastFailure.isNotEmpty()) Log.e("StreamingImport", "Direct download failed: $lastFailure")
                                            Toast.makeText(context, resources.getString(R.string.youtube_download_result, downloaded, failed, lastFailure), Toast.LENGTH_LONG).show()
                                        }
                                        downloadProgress = null
                                        if (standalone) back() else firstId?.let(openPlaylist)
                                    } catch (e: LibraryException) {
                                        error = problemText(e.problem)
                                    } catch (_: Exception) {
                                        error = R.string.error_import_file
                                    } finally {
                                        downloadProgress = null
                                        busy = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                        ) { Text(stringResource(if (service == ImportService.YOUTUBE || service == ImportService.SPOTIFY) R.string.download else R.string.create_playlists)) }
                    }
                }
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

private fun WantedTrack.remoteForDownload() = RemoteTrack(
    title = title,
    artists = artist.split(", ").filter { it.isNotBlank() },
    album = album,
    durationMs = durationMs,
    isrc = isrc,
    remoteId = remoteId,
    pageUrl = pageUrl,
)

private fun RemoteTrack.wanted(provider: ProviderId) = WantedTrack(
    title = title,
    artist = artists.joinToString(", "),
    album = album,
    durationMs = durationMs,
    isrc = isrc,
    source = provider.name,
    remoteId = remoteId,
    pageUrl = pageUrl,
)

@Composable
private fun pluralText(count: Int?): String = if (count == null) "" else pluralStringResource(R.plurals.n_songs, count, count)
