package `in`.schlk.ahoy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.clickable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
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
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import `in`.schlk.ahoy.importer.streaming.BOT_CHECK
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.importer.streaming.YouTubePlaylistProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.importer.free.FreeFile
import `in`.schlk.ahoy.importer.free.FreeMusicSource
import `in`.schlk.ahoy.importer.free.FreeTrack
import `in`.schlk.ahoy.importer.free.SourceId
import `in`.schlk.ahoy.importer.streaming.YouTubeEngine
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Match
import `in`.schlk.ahoy.library.Song
import `in`.schlk.ahoy.library.WantedTrack
import `in`.schlk.ahoy.library.matchTrack
import kotlinx.coroutines.CancellationException
import `in`.schlk.ahoy.library.DOWNLOAD_CANCELLED
import `in`.schlk.ahoy.library.DOWNLOAD_WAITING
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun freeAllowedHosts(source: SourceId) = when (source) {
    SourceId.INTERNET_ARCHIVE -> "archive.org .archive.org"
    SourceId.JAMENDO -> ".jamendo.com"
}

/** Queues one free-music file. Call [DownloadWorker.enqueue] once after the batch. */
internal suspend fun queueFreeDownload(library: Library, track: FreeTrack, file: FreeFile, entryId: String? = null): DownloadJob {
    val allowedHosts = freeAllowedHosts(track.source)
    val job = DownloadJob(
        id = UUID.randomUUID().toString(),
        source = track.source.name.lowercase(),
        url = file.url,
        allowedHosts = allowedHosts,
        checksumAlgorithm = file.sha1?.let { "SHA-1" },
        checksumHex = file.sha1,
        format = file.format.extension,
        title = file.title ?: track.title,
        artist = track.artist,
        album = track.album ?: track.title,
        durationMs = file.durationMs,
        pageUrl = track.pageUrl,
        licenceUrl = track.licenceUrl,
        credit = listOfNotNull(track.artist.ifEmpty { null }, track.termsNote).joinToString(" · "),
        entryId = entryId,
        createdAt = System.currentTimeMillis(),
    )
    library.upsert(job)
    return job
}

/**
 * Queues a Spotify or YouTube track; the worker finds the audio with the matching acquirer.
 * Call [DownloadWorker.enqueue] once after the batch.
 */
internal suspend fun queueStreamingDownload(library: Library, source: String, wanted: WantedTrack, entryId: String?, state: String = "queued"): DownloadJob {
    val job = DownloadJob(
        id = UUID.randomUUID().toString(),
        source = source,
        url = wanted.pageUrl.orEmpty(),
        allowedHosts = "", // the acquirers check their own hosts
        format = "m4a",
        title = wanted.title,
        artist = wanted.artist,
        album = wanted.album,
        durationMs = wanted.durationMs,
        pageUrl = wanted.pageUrl,
        credit = wanted.artist,
        entryId = entryId,
        createdAt = System.currentTimeMillis(),
        remoteId = wanted.remoteId,
        isrc = wanted.isrc,
        state = state,
    )
    library.upsert(job)
    return job
}

/**
 * Fallback when YouTube can't supply a Spotify/YouTube job: the same recording on Jamendo, then the Internet Archive.
 * Only a strict match counts (title, artist and length within 3 s, same version words), so a live take or a cover of
 * the song is never swapped in; without a known length nothing is close enough to trust.
 */
internal suspend fun findFreeAlternative(sources: List<FreeMusicSource>, job: DownloadJob): Pair<FreeTrack, FreeFile>? {
    val wantedMs = job.durationMs ?: return null
    val wanted = WantedTrack(job.title, job.artist, job.album, wantedMs, null)
    for (source in sources) {
        // A missing Jamendo key or an Archive outage just moves on to the next source.
        val results = runCatching { source.search("${job.artist} ${job.title}".trim(), 1) }.getOrDefault(emptyList())
        for (track in results.filter { it.downloadable }.take(FALLBACK_RESULTS_PER_SOURCE)) {
            val files = track.files.ifEmpty { runCatching { source.files(track) }.getOrDefault(emptyList()) }
            for (file in files) {
                val durationMs = file.durationMs ?: track.durationMs ?: continue
                // A one-recording Archive item names the song in the item title, its files only by file name;
                // an album item names songs per file. Either can be the match; length and artist still must agree.
                val titles = listOfNotNull(file.title, track.title).distinct()
                val candidates = titles.map { title ->
                    Song(
                        id = file.url, fileName = "", size = 0, mtime = 0, sha256 = file.url,
                        title = title, artist = track.artist, album = track.album.orEmpty(),
                        durationMs = durationMs, format = file.format.extension, addedAt = 0,
                    )
                }
                if (candidates.any { matchTrack(wanted, listOf(it)).status == Match.Status.MATCHED }) return track to file
            }
        }
    }
    return null
}

private const val FALLBACK_RESULTS_PER_SOURCE = 5

/** The same job, now fetching [file] over plain HTTPS; title and artist stay as the user asked for them. */
internal fun DownloadJob.switchedTo(track: FreeTrack, file: FreeFile) = copy(
    source = track.source.name.lowercase(),
    url = file.url,
    allowedHosts = freeAllowedHosts(track.source),
    checksumAlgorithm = file.sha1?.let { "SHA-1" },
    checksumHex = file.sha1,
    format = file.format.extension,
    pageUrl = track.pageUrl,
    licenceUrl = track.licenceUrl,
    credit = listOfNotNull(track.artist.ifEmpty { null }, track.termsNote).joinToString(" · "),
    remoteId = null,
    error = null,
)

/** Puts failed jobs back in the queue, keeping their playlist links; long lists go in batches unless Settings says otherwise. */
internal suspend fun retryDownloads(context: Context, library: Library, jobs: List<DownloadJob>) {
    if (jobs.isEmpty()) return
    val batches = ImportSettings.retryInBatches(context)
    // Leaving the screen must not stop a long list half way.
    withContext(NonCancellable) {
        jobs.forEachIndexed { index, job -> library.upsert(job.requeued(if (batches) batchState(index) else "queued")) }
        DownloadWorker.enqueue(context)
    }
}

internal fun DownloadJob.requeued(state: String = "queued") = copy(state = state, error = null, bytesDone = 0, bytesTotal = null)

/** Installs the latest verified yt-dlp. Returns the installed version (null on failure) and a line for a toast. */
internal suspend fun updateYouTubeEngine(context: Context): Pair<String?, String> = try {
    val result = YouTubeEngine.update(context)
    result.installed to if (result.updated) {
        context.getString(R.string.youtube_engine_updated, result.previous, result.installed)
    } else {
        context.getString(R.string.youtube_engine_current, result.installed)
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null to context.getString(R.string.youtube_engine_update_failed, e.message.orEmpty())
}

private fun DownloadJob.refusedByYouTube() =
    state == "failed" && (source == DownloadWorker.SOURCE_SPOTIFY || source == DownloadWorker.SOURCE_YOUTUBE) && "403" in error.orEmpty()

/** Download errors in words; the raw text stays for anything unrecognised. */
@Composable
internal fun readableDownloadError(error: String?): String = when {
    error == null -> stringResource(R.string.download_failed)
    error == DOWNLOAD_CANCELLED -> stringResource(R.string.download_cancelled)
    BOT_CHECK in error -> stringResource(R.string.error_youtube_bot_check) // before 403: the text includes the video id
    "403" in error -> stringResource(R.string.error_youtube_refused)
    "Errno 7" in error || "Unable to resolve host" in error || "No address associated" in error -> stringResource(R.string.error_no_network)
    // The import module reports these in English; only Spotify jobs get them, and those rows open the video picker.
    "No close YouTube match" in error || "No YouTube results" in error -> stringResource(R.string.error_no_youtube_match)
    "YouTube audio is unavailable" in error -> stringResource(R.string.error_youtube_unavailable)
    else -> error
}

/**
 * Downloads show a progress notification, so on Android 13+ ask for it first.
 * The action runs whatever the answer: a denied notification never blocks a download.
 */
@Composable
fun rememberNotificationGate(): (action: () -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.invoke()
        pending = null
    }
    return { action ->
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pending = action
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }
}

internal fun DownloadJob.isActive() = state in ACTIVE_STATES
internal val ACTIVE_STATES = setOf("queued", "running", DOWNLOAD_WAITING)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(library: Library) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val jobs by library.downloads.collectAsStateWithLifecycle(emptyList())
    var updatingEngine by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<DownloadJob?>(null) }
    picking?.let { job ->
        PickYouTubeMatch(job, onDismiss = { picking = null }, onPick = { video ->
            picking = null
            scope.launch { useYouTubeVideo(context, library, job, video) }
        })
    }
    val refused = jobs.filter { it.refusedByYouTube() }
    // Running first so progress sits at the top; newest finished first.
    val sections = listOf(
        R.string.downloads_active to jobs.filter { it.isActive() }.sortedBy { listOf("running", "queued", DOWNLOAD_WAITING).indexOf(it.state) },
        R.string.downloads_failed to jobs.filter { it.state == "failed" },
        R.string.downloads_finished to jobs.filter { it.state == "done" }.reversed(),
    ).filter { it.second.isNotEmpty() }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.downloads)) },
            actions = {
                if (jobs.any { it.state == "done" }) {
                    TextButton(onClick = { scope.launch { library.clearFinishedDownloads() } }) { Text(stringResource(R.string.clear_finished)) }
                }
            },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            if (sections.isEmpty()) item { Text(stringResource(R.string.no_downloads), Modifier.padding(24.dp)) }
            // Most YouTube refusals come from an outdated yt-dlp: offer the fix where the failures are.
            if (refused.isNotEmpty()) item(key = "engine") {
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(pluralStringResource(R.plurals.youtube_refused_n, refused.size, refused.size))
                        Button(
                            enabled = !updatingEngine,
                            onClick = {
                                scope.launch {
                                    updatingEngine = true
                                    val (installed, message) = updateYouTubeEngine(context)
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                    if (installed != null) retryDownloads(context, library, refused)
                                    updatingEngine = false
                                }
                            },
                            modifier = Modifier.padding(top = 8.dp),
                        ) { Text(stringResource(if (updatingEngine) R.string.updating else R.string.update_and_retry)) }
                    }
                }
            }
            sections.forEach { (header, list) ->
                item(key = "header-$header") {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(header), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (header == R.string.downloads_failed) {
                            TextButton(onClick = { scope.launch { retryDownloads(context, library, list) } }) { Text(stringResource(R.string.retry_all)) }
                        }
                    }
                }
                items(list, key = { it.id }) { job ->
                    DownloadRow(
                        job,
                        retry = { scope.launch { retryDownloads(context, library, listOf(job)) } },
                        remove = { scope.launch { library.deleteDownload(job.id) } },
                        pick = { picking = job },
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(job: DownloadJob, retry: () -> Unit, remove: () -> Unit, pick: () -> Unit) {
    // A Spotify song YouTube had no confident match for: the user picks the video instead.
    val pickable = job.state == "failed" && job.source == DownloadWorker.SOURCE_SPOTIFY
    ListItem(
        modifier = if (pickable) Modifier.clickable(onClick = pick) else Modifier,
        colors = rowColors(),
        headlineContent = { Text(job.title, maxLines = 1) },
        supportingContent = {
            Column {
                Text(listOfNotNull(job.artist.ifEmpty { null }, sourceLabel(job.source)).joinToString(" · "), maxLines = 1)
                when (job.state) {
                    "running" -> {
                        val total = job.bytesTotal
                        val progress = Modifier.fillMaxWidth().padding(top = 6.dp)
                        // Spotify and YouTube report no byte counts, so they get the indeterminate bar.
                        if (total != null && total > 0) LinearProgressIndicator(progress = { job.bytesDone.toFloat() / total }, modifier = progress)
                        else LinearProgressIndicator(progress)
                    }
                    // A queued job with an error is waiting to retry after a dropped connection.
                    "queued" -> Text(job.error?.let { stringResource(R.string.download_retrying, readableDownloadError(it)) } ?: stringResource(R.string.download_waiting), maxLines = 2)
                    DOWNLOAD_WAITING -> Text(stringResource(R.string.download_waiting_batch), maxLines = 2)
                    "failed" -> Text(readableDownloadError(job.error), color = MaterialTheme.colorScheme.error, maxLines = 3)
                }
            }
        },
        trailingContent = {
            when (job.state) {
                "done" -> Icon(Icons.Default.Check, stringResource(R.string.downloaded))
                "failed" -> Row {
                    if (pickable) IconButton(onClick = pick) { Icon(Icons.Default.Search, stringResource(R.string.pick_youtube_match)) }
                    IconButton(onClick = retry) { Icon(Icons.Default.Refresh, stringResource(R.string.retry)) }
                    IconButton(onClick = remove) { Icon(Icons.Default.Close, stringResource(R.string.remove)) }
                }
                "queued", DOWNLOAD_WAITING -> IconButton(onClick = remove) { Icon(Icons.Default.Close, stringResource(R.string.cancel_download)) }
            }
        },
    )
}

private fun sourceLabel(source: String) = when (source) {
    DownloadWorker.SOURCE_SPOTIFY -> "Spotify"
    DownloadWorker.SOURCE_YOUTUBE -> "YouTube"
    "internet_archive" -> "Internet Archive"
    "jamendo" -> "Jamendo"
    else -> source
}

/** Search results nearest the wanted length first (unknown lengths last); YouTube's own order breaks ties. */
internal fun <T> closestFirst(results: List<T>, wantedMs: Long?, durationMs: (T) -> Long?): List<T> =
    if (wantedMs == null) results else results.sortedBy { r -> durationMs(r)?.let { kotlin.math.abs(it - wantedMs) } ?: Long.MAX_VALUE }

/**
 * Lets the user choose the YouTube video for a Spotify song the automatic match gave up on. The query is
 * editable, which is the "looser" search: drop the artist, a subtitle or "remastered" and search again.
 */
@Composable
private fun PickYouTubeMatch(job: DownloadJob, onDismiss: () -> Unit, onPick: (RemoteTrack) -> Unit) {
    val context = LocalContext.current
    val provider = remember { YouTubePlaylistProvider(context) }
    var query by remember { mutableStateOf("${job.artist} ${job.title}".trim()) }
    var searched by remember { mutableStateOf(query) }
    var results by remember { mutableStateOf<List<RemoteTrack>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(searched) {
        results = null
        error = null
        try {
            results = closestFirst(provider.search(searched, 8), job.durationMs) { it.durationMs }.take(3)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pick_youtube_match)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.pick_youtube_wanted, job.title, job.artist, job.durationMs?.let(::formatDuration) ?: "?"),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    trailingIcon = { IconButton(onClick = { searched = query.trim() }) { Icon(Icons.Default.Search, stringResource(R.string.search)) } },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                )
                when {
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                    results == null -> Column {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.searching_youtube_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                    }
                    results!!.isEmpty() -> Text(stringResource(R.string.no_results))
                    else -> results!!.forEach { video ->
                        ListItem(
                            modifier = Modifier.clickable { onPick(video) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(video.title, maxLines = 2) },
                            supportingContent = {
                                Text(listOfNotNull(video.artists.firstOrNull(), video.durationMs?.let(::formatDuration)).joinToString(" · "), maxLines = 1)
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Turns the failed Spotify job into a YouTube job for [video], keeping its title, artist and playlist entry. */
private suspend fun useYouTubeVideo(context: Context, library: Library, job: DownloadJob, video: RemoteTrack) {
    val page = video.pageUrl ?: "https://www.youtube.com/watch?v=${video.remoteId}"
    library.upsert(job.copy(
        source = DownloadWorker.SOURCE_YOUTUBE, url = page, pageUrl = page, remoteId = video.remoteId,
        state = "queued", error = null, bytesDone = 0, bytesTotal = null,
    ))
    DownloadWorker.enqueue(context)
}
