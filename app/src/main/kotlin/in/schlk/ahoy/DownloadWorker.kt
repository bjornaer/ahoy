package `in`.schlk.ahoy

import android.app.NotificationChannel
import kotlinx.coroutines.CoroutineScope
import androidx.work.await
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import `in`.schlk.ahoy.downloader.Checksum
import `in`.schlk.ahoy.downloader.DownloadException
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import `in`.schlk.ahoy.importer.free.InternetArchiveSource
import `in`.schlk.ahoy.importer.free.JamendoSource
import `in`.schlk.ahoy.importer.streaming.Acquired
import `in`.schlk.ahoy.importer.streaming.AudioAcquirer
import `in`.schlk.ahoy.importer.streaming.BOT_CHECK
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import `in`.schlk.ahoy.importer.streaming.SecretStore
import `in`.schlk.ahoy.importer.streaming.SpotifyAudioAcquirer
import `in`.schlk.ahoy.importer.streaming.YouTubeAudioAcquirer
import `in`.schlk.ahoy.importer.streaming.YouTubePlaylistProvider
import `in`.schlk.ahoy.library.DOWNLOAD_WAITING
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.LibraryException
import `in`.schlk.ahoy.library.Provenance
import `in`.schlk.ahoy.library.SongState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal enum class DownloadOutcome { SUCCESS, RETRY, FAILED }

/**
 * Runs one queued job to the end. Jobs with an [acquirer] (Spotify, YouTube) let it find and save the audio;
 * the rest are plain HTTPS files fetched with [downloadFile].
 */
internal suspend fun processDownloadJob(
    library: Library,
    queued: DownloadJob,
    context: Context? = null,
    acquirer: AudioAcquirer? = null,
    /** For acquirer jobs: the same song from a free source, as a rewritten job, when the acquirer has none. */
    freeFallback: (suspend (DownloadJob) -> DownloadJob?)? = null,
    downloadFile: suspend (DownloadRequest, File, (Long, Long?) -> Unit) -> File = { request, file, progress ->
        download(request, file, progress)
    },
    onProgress: (done: Long, total: Long?) -> Unit = { _, _ -> },
): DownloadOutcome {
    // The worker reads a batch up front; the user may have removed this one from the Downloads tab since.
    val job = library.downloadJob(queued.id) ?: return DownloadOutcome.SUCCESS
    if (job.state == "failed") return DownloadOutcome.FAILED
    val entryId = job.entryId
    val fileName = "${job.id}.${job.format}"
    try {
        // Already ingested on an earlier run that died before marking the job done, or the same Spotify/YouTube
        // track already downloaded for another playlist: link that song instead of fetching a second copy.
        val existing = (job.songId?.let { library.songs(listOf(it)).firstOrNull() } ?: library.songByFileName(fileName))
            ?.takeIf { it.state == SongState.PRESENT }
            ?: job.remoteId?.takeIf { it.isNotEmpty() }?.let { library.downloadedSong(it) }
        if (existing != null) {
            if (entryId != null) linkEntry(library, entryId, existing.id)
            library.upsert(job.copy(state = "done", songId = existing.id, error = null))
            return DownloadOutcome.SUCCESS
        }

        library.upsert(job.copy(state = "running", error = null))
        library.root.incoming.mkdirs()
        val output = if (acquirer != null) {
            when (val result = acquirer.acquire(job.remoteTrack(), library.root.incoming)) {
                is Acquired.Saved -> result.file
                is Acquired.Unavailable -> {
                    val alternative = freeFallback?.invoke(job)
                    if (alternative != null) {
                        library.upsert(alternative)
                        return processDownloadJob(library, alternative, context, downloadFile = downloadFile, onProgress = onProgress)
                    }
                    library.upsert(job.copy(state = "failed", error = result.message))
                    return DownloadOutcome.FAILED
                }
            }
        } else {
            val part = File(library.root.incoming, "${job.id}.part")
            val algorithm = job.checksumAlgorithm
            val hex = job.checksumHex
            val checksum = if (algorithm != null && hex != null) Checksum(algorithm, hex) else null
            val request = DownloadRequest(job.url, job.allowedHosts.split(' ').filter { it.isNotBlank() }.toSet(), checksum)
            downloadFile(request, part, onProgress)
            File(library.root.incoming, fileName).also {
                it.delete()
                if (!part.renameTo(it)) throw IOException("Could not move the downloaded audio into place")
            }
        }
        val song = library.ingest(output, Provenance(job.source, job.pageUrl, job.licenceUrl, job.credit))
        job.remoteId?.takeIf { it.isNotEmpty() }?.let { library.setSongRemoteId(song.id, it) }
        library.upsert(job.copy(state = "running", songId = song.id))
        if (entryId != null) linkEntry(library, entryId, song.id)
        library.upsert(job.copy(state = "done", songId = song.id, error = null))
        library.duplicates()
        if (context != null) enrichDownloadedSong(context, library, song.id, job.title, job.artist, job.isrc, job.remoteId?.takeIf { job.source == DownloadWorker.SOURCE_SPOTIFY })
        return DownloadOutcome.SUCCESS
    } catch (e: CancellationException) {
        throw e
    } catch (e: DownloadException) {
        val retry = e.retryable
        library.upsert(job.copy(state = if (retry) "queued" else "failed", error = e.message))
        return if (retry) DownloadOutcome.RETRY else DownloadOutcome.FAILED
    } catch (e: IOException) {
        library.upsert(job.copy(state = "queued", error = e.message))
        return DownloadOutcome.RETRY
    } catch (e: Exception) {
        library.upsert(job.copy(state = "failed", error = e.message))
        return DownloadOutcome.FAILED
    }
}

/** The song is in the library either way; an entry the user removed meanwhile just has nothing to link. */
private suspend fun linkEntry(library: Library, entryId: String, songId: String) {
    try {
        library.assignSong(entryId, songId)
    } catch (e: LibraryException) {
        if (e.problem != LibraryException.Problem.NOT_FOUND) throw e
    }
}

private fun DownloadJob.remoteTrack() = RemoteTrack(
    title = title,
    artists = artist.split(", ").filter { it.isNotBlank() },
    album = album,
    durationMs = durationMs,
    isrc = isrc,
    remoteId = remoteId,
    pageUrl = pageUrl,
)

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val library = Library.get(applicationContext)
        library.requeueRunningDownloads()
        val youtube = YouTubeAudioAcquirer(applicationContext)
        val botCheck = BotCheckBreaker()
        val acquirers = mapOf(
            SOURCE_YOUTUBE to botCheck.guard(youtube),
            SOURCE_SPOTIFY to botCheck.guard(SpotifyAudioAcquirer(YouTubePlaylistProvider(applicationContext), youtube)),
        )
        val jamendoKey = SecretStore(applicationContext, "jamendo_credentials")
        // Jamendo first: its catalogue is licensed for download; the Archive is the wider net.
        val freeSources = listOf(
            JamendoSource(clientId = { jamendoKey.get("client_id") }, cacheDir = File(applicationContext.cacheDir, "jamendo")),
            InternetArchiveSource(),
        )
        val freeFallback: suspend (DownloadJob) -> DownloadJob? = { job ->
            findFreeAlternative(freeSources, job)?.let { (track, file) -> job.switchedTo(track, file) }
        }
        // Written from the download threads, read by the ticker below.
        val active = ConcurrentHashMap<String, Pair<Long, Long?>>()

        showForeground(foregroundInfo(applicationContext.getString(R.string.notification_preparing)))
        // One tick a second: progress into the database for the Downloads tab, and into the notification.
        val ticker = launch {
            while (true) {
                delay(1_000)
                val snapshot = active.toMap()
                snapshot.forEach { (id, progress) -> library.setDownloadProgress(id, progress.first, progress.second) }
                val done = snapshot.values.sumOf { it.first }
                val total = snapshot.values.mapNotNull { it.second }.sum()
                val text = if (total > 0) {
                    applicationContext.getString(R.string.notification_progress, snapshot.size, done / 1_000_000, total / 1_000_000)
                } else {
                    applicationContext.getString(R.string.notification_active, snapshot.size)
                }
                showForeground(foregroundInfo(text))
            }
        }
        var added = 0
        var failed = 0
        val semaphore = Semaphore(2)
        // YouTube refuses bursts, so Spotify/YouTube jobs go one at a time with a pause between them.
        val streamingGate = Semaphore(1)
        try {
            while (true) {
                val jobs = library.pendingDownloads()
                if (jobs.isEmpty()) break
                val outcomes = jobs.map { job ->
                    async {
                        val acquirer = acquirers[job.source]
                        suspend fun run() = semaphore.withPermit {
                            active[job.id] = 0L to null
                            try {
                                processDownloadJob(library, job, context = applicationContext, acquirer = acquirer, freeFallback = freeFallback, onProgress = { done, total ->
                                    active[job.id] = done to total
                                })
                            } finally {
                                active -= job.id
                            }
                        }
                        if (acquirer == null) run() else streamingGate.withPermit { run().also { if (!botCheck.tripped) delay(STREAMING_PAUSE_MS) } }
                    }
                }.awaitAll()
                added += outcomes.count { it == DownloadOutcome.SUCCESS }
                failed += outcomes.count { it == DownloadOutcome.FAILED }
                if (DownloadOutcome.RETRY in outcomes) return@withContext Result.retry()
            }
        } finally {
            ticker.cancel()
            if (botCheck.tripped) BotCheckRetryWorker.enqueue(applicationContext)
        }
        val waiting = library.waitingDownloadCount() > 0
        val wait = if (botCheck.tripped) NextBatchWorker.BLOCKED_WAIT_MINUTES else NextBatchWorker.WAIT_MINUTES
        if (waiting) NextBatchWorker.enqueue(applicationContext, wait, restart = added + failed > 0)
        notifyFinished(added, failed, nextBatchMinutes = wait.takeIf { waiting })
        Result.success()
    }

    /** The progress notification goes away with the worker; this one says how it ended. */
    private fun notifyFinished(added: Int, failed: Int, nextBatchMinutes: Long?) {
        if (added + failed == 0) return
        if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val resources = applicationContext.resources
        val title = if (failed == 0) resources.getQuantityString(R.plurals.downloads_finished, added, added)
            else resources.getString(R.string.downloads_finished_with_failures, added, failed)
        val notification = NotificationCompat.Builder(applicationContext, WORK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(nextBatchMinutes?.let { resources.getString(R.string.next_batch_in, it) })
            .setContentIntent(openApp(applicationContext, DONE_NOTIFICATION_ID, MainActivity.ACTION_OPEN_DOWNLOADS))
            .setAutoCancel(true)
            .build()
        applicationContext.getSystemService(NotificationManager::class.java).notify(DONE_NOTIFICATION_ID, notification)
    }

    private fun foregroundInfo(text: String) = workForeground(
        applicationContext, NOTIFICATION_ID, applicationContext.getString(R.string.notification_downloads_title), text,
        MainActivity.ACTION_OPEN_DOWNLOADS, android.R.drawable.stat_sys_download,
        cancel = PendingIntent.getBroadcast(
            applicationContext, 0, Intent(applicationContext, CancelDownloadsReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        ),
    )

    companion object {
        const val SOURCE_SPOTIFY = "spotify"
        const val SOURCE_YOUTUBE = "youtube"
        private const val STREAMING_PAUSE_MS = 6_000L
        private const val NOTIFICATION_ID = 42
        private const val DONE_NOTIFICATION_ID = 45
        private const val WORK_NAME = "free-music-downloads"

        /** The notification's Cancel: no more downloads until the user retries them. */
        suspend fun cancelAll(context: Context) {
            // ponytail: a job the worker is writing at this moment can still land as queued; Retry/next start picks it up.
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME).await()
            BotCheckRetryWorker.cancel(context)
            NextBatchWorker.cancel(context)
            Library.get(context).cancelPendingDownloads()
        }

        /** Call once after queueing a batch of jobs. */
        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (ImportSettings.allowMobileData(context)) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
            // APPEND, not KEEP: a worker that has just seen an empty queue and is finishing would swallow this job.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

/**
 * After YouTube's first bot check, answers the rest of the run's songs with the same error without asking YouTube:
 * more requests only prolong the block. Songs already downloaded or found at a free source still finish.
 */
internal class BotCheckBreaker {
    @Volatile private var refusal: Acquired.Unavailable? = null
    val tripped get() = refusal != null

    fun guard(acquirer: AudioAcquirer) = object : AudioAcquirer by acquirer {
        override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired =
            refusal ?: acquirer.acquire(track, incomingDir).also { if (it is Acquired.Unavailable && it.botCheck) refusal = it }
    }
}

/** Songs per batch. Bigger playlists get a "Download in batches" choice. */
internal const val BATCH_SIZE = 25

/** The state for the [index]th job of a batched download: the first batch starts now, the rest wait for [NextBatchWorker]. */
internal fun batchState(index: Int) = if (index < BATCH_SIZE) "queued" else DOWNLOAD_WAITING

/** Puts the songs YouTube's bot check stopped back in the queue, a batch at a time; returns how many. */
internal suspend fun requeueBotChecked(library: Library): Int {
    val blocked = library.downloads.first().filter { it.state == "failed" && BOT_CHECK in it.error.orEmpty() }
    blocked.forEachIndexed { index, job -> library.upsert(job.requeued(batchState(index))) }
    return blocked.size
}

/**
 * Retries bot-checked downloads about 30, 60 and 120 minutes after the block, then leaves them to the user.
 * Its own work rather than a delay on [DownloadWorker], so new downloads don't queue up behind the wait.
 */
class BotCheckRetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (runAttemptCount >= MAX_RETRIES || requeueBotChecked(Library.get(applicationContext)) == 0) return Result.success()
        DownloadWorker.enqueue(applicationContext)
        return Result.retry() // comes back later to see whether the block lasted
    }

    companion object {
        private const val WORK_NAME = "bot-check-retry"
        private const val MAX_RETRIES = 3
        private const val WAIT_MINUTES = 30L

        // ponytail: KEEP, so a retry that is blocked again can't restart the count; a new block within
        // the last wait gets no retries of its own.
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<BotCheckRetryWorker>()
                .setInitialDelay(WAIT_MINUTES, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WAIT_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}

/**
 * Releases the next batch of held-back songs. [DownloadWorker] schedules it when a run ends, so the wait counts from
 * the last download and batches never pile up while the phone is offline.
 */
class NextBatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (Library.get(applicationContext).releaseWaitingDownloads(BATCH_SIZE) > 0) DownloadWorker.enqueue(applicationContext)
        return Result.success()
    }

    companion object {
        const val WAIT_MINUTES = 15L
        /** After a bot check; longer than [BotCheckRetryWorker]'s first wait, so the blocked songs go first. */
        const val BLOCKED_WAIT_MINUTES = 60L
        private const val WORK_NAME = "next-download-batch"

        /** [restart] the wait after a run that downloaded something; an empty run (each app start) must not push it back. */
        fun enqueue(context: Context, waitMinutes: Long, restart: Boolean) {
            val request = OneTimeWorkRequestBuilder<NextBatchWorker>().setInitialDelay(waitMinutes, TimeUnit.MINUTES).build()
            val policy = if (restart) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}

/**
 * Shows the progress notification if Android allows it. Work that starts while the app is closed (a later batch, a retry)
 * may not become a foreground service; it then runs as a plain job, which the system stops after about 10 minutes and
 * starts again later.
 */
internal suspend fun CoroutineWorker.showForeground(info: ForegroundInfo) {
    try {
        setForeground(info)
    } catch (e: CancellationException) {
        throw e // also an IllegalStateException
    } catch (_: IllegalStateException) {
    }
}

internal const val WORK_CHANNEL_ID = "downloads"

/** A low-importance ongoing notification for a long-running worker; tapping it opens the app ([action] picks the tab). */
internal fun workForeground(context: Context, id: Int, title: String, text: String, action: String?, icon: Int, cancel: PendingIntent? = null): ForegroundInfo {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(WORK_CHANNEL_ID, context.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW))
    val notification = NotificationCompat.Builder(context, WORK_CHANNEL_ID)
        .setSmallIcon(icon)
        .setContentTitle(title)
        .setContentText(text)
        .setContentIntent(openApp(context, id, action))
        .setOngoing(true)
        .apply { if (cancel != null) addAction(0, context.getString(R.string.cancel_all), cancel) }
        .build()
    return if (Build.VERSION.SDK_INT >= 34) {
        ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
        ForegroundInfo(id, notification)
    }
}

private fun openApp(context: Context, requestCode: Int, action: String?) = PendingIntent.getActivity(
    context,
    requestCode,
    Intent(context, MainActivity::class.java).setAction(action),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** Cancel on the download notification. Not exported: only our own PendingIntent reaches it. */
class CancelDownloadsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { DownloadWorker.cancelAll(context.applicationContext) } finally { pending.finish() }
        }
    }
}
