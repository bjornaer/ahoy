package `in`.schlk.ahoy

import android.content.Context
import androidx.core.content.edit

enum class ImportService(val preferenceKey: String) {
    FILE("file"),
    SPOTIFY("spotify"),
    YOUTUBE("youtube"),
    FREE_MUSIC("free_music"),
}

object ImportSettings {
    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun noticeNeeded(context: Context, service: ImportService): Boolean =
        !prefs(context).getBoolean("notice_${service.preferenceKey}", false)

    fun markNoticeSeen(context: Context, service: ImportService) {
        prefs(context).edit { putBoolean("notice_${service.preferenceKey}", true) }
    }

    fun resetNotices(context: Context) {
        prefs(context).edit { ImportService.entries.forEach { remove("notice_${it.preferenceKey}") } }
    }

    fun allowMobileData(context: Context): Boolean = prefs(context).getBoolean("allow_mobile_data", false)

    fun setAllowMobileData(context: Context, allow: Boolean) {
        prefs(context).edit { putBoolean("allow_mobile_data", allow) }
    }

    /** Whether "Retry all" on a long list goes a batch at a time, like "Download in batches". */
    fun retryInBatches(context: Context): Boolean = prefs(context).getBoolean("retry_in_batches", true)

    fun setRetryInBatches(context: Context, batches: Boolean) {
        prefs(context).edit { putBoolean("retry_in_batches", batches) }
    }
}
