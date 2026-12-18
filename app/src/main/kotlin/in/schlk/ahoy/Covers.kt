package `in`.schlk.ahoy

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.flow.first

/**
 * Looks up covers for songs that have none, for the whole library or one playlist. Runs as a worker
 * because MusicBrainz's one-request-a-second limit makes a big library take minutes.
 */
class CoverWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val library = Library.get(applicationContext)
        val playlistId = inputData.getString(KEY_PLAYLIST)
        val songs = if (playlistId == null) library.songs.first()
        else library.songs(library.entriesNow(playlistId).mapNotNull { it.songId })
        val missing = songs.distinctBy { it.id }.filter { it.artist.isNotBlank() && !artFile(applicationContext, it.id).isFile }
        if (missing.isEmpty()) return Result.success()
        val title = applicationContext.getString(R.string.finding_covers)
        var found = 0
        missing.forEachIndexed { index, song ->
            showForeground(workForeground(applicationContext, NOTIFICATION_ID, title,
                applicationContext.getString(R.string.n_of_m, index + 1, missing.size), null, android.R.drawable.stat_sys_download))
            if (findMissingCover(applicationContext, library, song)) found++
        }
        notifyDone(found, missing.size)
        return Result.success()
    }

    private fun notifyDone(found: Int, of: Int) {
        if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val notification = NotificationCompat.Builder(applicationContext, WORK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(applicationContext.getString(R.string.covers_found, found, of))
            .setAutoCancel(true)
            .build()
        applicationContext.getSystemService(NotificationManager::class.java).notify(DONE_NOTIFICATION_ID, notification)
    }

    companion object {
        private const val KEY_PLAYLIST = "playlist"
        private const val NOTIFICATION_ID = 43
        private const val DONE_NOTIFICATION_ID = 44

        /** [playlistId] null: the whole library. Requests queue behind each other. */
        fun enqueue(context: Context, playlistId: String?) {
            val request = OneTimeWorkRequestBuilder<CoverWorker>()
                .setInputData(workDataOf(KEY_PLAYLIST to playlistId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("covers", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
