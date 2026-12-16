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
import kotlinx.coroutines.launch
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
internal suspend fun queueStreamingDownload(library: Library, source: String, wanted: WantedTrack, entryId: String?): DownloadJob {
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
                val candidate = Song(
                    id = file.url, fileName = "", size = 0, mtime = 0, sha256 = file.url,
                    title = file.title ?: track.title, artist = track.artist, album = track.album.orEmpty(),
                    durationMs = file.durationMs ?: track.durationMs ?: continue,
                    format = file.format.extension, addedAt = 0,
                )
                if (matchTrack(wanted, listOf(candidate)).status == Match.Status.MATCHED) return track to file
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

/** Puts failed jobs back in the queue, keeping their playlist links. */
internal suspend fun retryDownloads(context: Context, library: Library, jobs: List<DownloadJob>) {
    if (jobs.isEmpty()) return
    for (job in jobs) library.upsert(job.copy(state = "queued", error = null, bytesDone = 0, bytesTotal = null))
    DownloadWorker.enqueue(context)
}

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
    "403" in error -> stringResource(R.string.error_youtube_refused)
    "Errno 7" in error || "Unable to resolve host" in error || "No address associated" in error -> stringResource(R.string.error_no_network)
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

internal fun DownloadJob.isActive() = state == "queued" || state == "running"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(library: Library) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val jobs by library.downloads.collectAsStateWithLifecycle(emptyList())
    var updatingEngine by remember { mutableStateOf(false) }
    val refused = jobs.filter { it.refusedByYouTube() }
    // Running first so progress sits at the top; newest finished first.
    val sections = listOf(
        R.string.downloads_active to jobs.filter { it.isActive() }.sortedBy { if (it.state == "running") 0 else 1 },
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
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(job: DownloadJob, retry: () -> Unit, remove: () -> Unit) {
    ListItem(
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
                    "failed" -> Text(readableDownloadError(job.error), color = MaterialTheme.colorScheme.error, maxLines = 3)
                }
            }
        },
        trailingContent = {
            when (job.state) {
                "done" -> Icon(Icons.Default.Check, stringResource(R.string.downloaded))
                "failed" -> Row {
                    IconButton(onClick = retry) { Icon(Icons.Default.Refresh, stringResource(R.string.retry)) }
                    IconButton(onClick = remove) { Icon(Icons.Default.Close, stringResource(R.string.remove)) }
                }
                "queued" -> IconButton(onClick = remove) { Icon(Icons.Default.Close, stringResource(R.string.cancel_download)) }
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
