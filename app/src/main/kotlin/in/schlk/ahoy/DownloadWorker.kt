package `in`.schlk.ahoy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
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
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Provenance
import `in`.schlk.ahoy.library.SongState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal enum class DownloadOutcome { SUCCESS, RETRY, FAILED }

internal suspend fun processDownloadJob(
    library: Library,
    job: DownloadJob,
    context: Context? = null,
    downloadFile: suspend (DownloadRequest, File, (Long, Long?) -> Unit) -> File = { request, file, progress ->
        download(request, file, progress)
    },
    onProgress: (done: Long, total: Long?) -> Unit = { _, _ -> },
): DownloadOutcome {
    val fileName = "${job.id}.${job.format}"
    val entryId = job.entryId
    val checksumAlgorithm = job.checksumAlgorithm
    val checksumHex = job.checksumHex
    try {
        val existing = library.songByFileName(fileName)?.takeIf { it.state == SongState.PRESENT }
        if (existing != null) {
            if (entryId != null) library.assignSong(entryId, existing.id)
            library.upsert(job.copy(state = "done", songId = existing.id, error = null))
            return DownloadOutcome.SUCCESS
        }

        library.upsert(job.copy(state = "running", error = null))
        library.root.incoming.mkdirs()
        val part = File(library.root.incoming, "${job.id}.part")
        val checksum = if (checksumAlgorithm != null && checksumHex != null) Checksum(checksumAlgorithm, checksumHex) else null
        val request = DownloadRequest(job.url, job.allowedHosts.split(' ').filter { it.isNotBlank() }.toSet(), checksum)
        downloadFile(request, part, onProgress)
        val output = File(library.root.incoming, fileName)
        output.delete()
        if (!part.renameTo(output)) throw IOException("Could not move the downloaded audio into place")
        val song = library.ingest(output, Provenance(job.source, job.pageUrl, job.licenceUrl, job.credit))
        library.upsert(job.copy(songId = song.id))
        if (entryId != null) library.assignSong(entryId, song.id)
        library.upsert(job.copy(state = "done", songId = song.id, error = null))
        library.duplicates()
        if (context != null) enrichDownloadedSong(context, library, song.id, job.title, job.artist, null)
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

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val library = Library.get(applicationContext)
        library.requeueRunningDownloads()
        val active = mutableMapOf<String, Pair<Long, Long?>>()
        var notificationAt = 0L
        suspend fun notifyProgress() {
            val now = System.currentTimeMillis()
            if (now - notificationAt < 1_000) return
            notificationAt = now
            val done = active.values.sumOf { it.first }
            val total = active.values.mapNotNull { it.second }.sum()
            val text = if (total > 0) "${active.size} downloads · ${done / 1_000_000}/${total / 1_000_000} MB" else "${active.size} downloads"
            setForeground(foregroundInfo(text))
        }

        setForeground(foregroundInfo("Preparing downloads"))
        val semaphore = Semaphore(2)
        while (true) {
            val jobs = library.pendingDownloads()
            if (jobs.isEmpty()) break
            val outcomes = jobs.map { job ->
                async {
                    semaphore.withPermit {
                        active[job.id] = 0L to null
                        val outcome = processDownloadJob(library, job, context = applicationContext, onProgress = { done, total ->
                            active[job.id] = done to total
                        })
                        active -= job.id
                        notifyProgress()
                        outcome
                    }
                }
            }.awaitAll()
            if (DownloadOutcome.RETRY in outcomes) return@withContext Result.retry()
        }
        Result.success()
    }

    private fun foregroundInfo(text: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Ahoy downloads")
            .setContentText(text)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 42
        private const val WORK_NAME = "free-music-downloads"

        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (ImportSettings.allowMobileData(context)) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
