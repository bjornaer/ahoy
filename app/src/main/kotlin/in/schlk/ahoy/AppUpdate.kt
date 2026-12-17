package `in`.schlk.ahoy

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import `in`.schlk.ahoy.downloader.Checksum
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.GITHUB_HOSTS
import `in`.schlk.ahoy.downloader.download
import `in`.schlk.ahoy.downloader.latestGitHubRelease
import java.io.File
import java.io.IOException

/**
 * Updates Ahoy from its GitHub releases. The release job publishes ahoy-<tag>.apk and ahoy-<tag>.apk.sha256;
 * the APK is installed only when its SHA-256 matches, and Android itself refuses it unless it is signed with
 * the same key as the installed app, so a swapped file can't get in.
 */
internal object AppUpdate {
    private const val RELEASES = "https://github.com/bjornaer/ahoy/releases"

    /** The tag of a newer release (e.g. "v1.1.0"), once [check] has found one. */
    var available by mutableStateOf<String?>(null)
        private set
    var installing by mutableStateOf(false)
        private set
    private var checked = false

    fun installedVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    enum class Checked { NEWER, UP_TO_DATE, DEV_BUILD, FAILED }

    /**
     * Once per app start, where offline or a GitHub hiccup just means no banner this time;
     * [force] (Settings' "Check for updates") asks again and says how it went.
     */
    suspend fun check(context: Context, force: Boolean = false): Checked {
        if (checked && !force) return if (available != null) Checked.NEWER else Checked.UP_TO_DATE
        checked = true
        // Local "dev" builds have no number (and another package id), so there is nothing to update them to.
        val current = versionCode(installedVersion(context)) ?: return Checked.DEV_BUILD
        val latest = withContext(Dispatchers.IO) { runCatching { latestGitHubRelease(RELEASES) }.getOrNull() } ?: return Checked.FAILED
        available = latest.takeIf { (versionCode(it) ?: 0) > current }
        return if (available != null) Checked.NEWER else Checked.UP_TO_DATE
    }

    suspend fun install(context: Context) {
        val tag = available ?: return
        if (installing) return
        installing = true
        try {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
                val name = "ahoy-$tag.apk"
                val sums = download(DownloadRequest("$RELEASES/download/$tag/$name.sha256", GITHUB_HOSTS), File(dir, "sha256"))
                val sha256 = sha256From(sums.readText()) ?: throw IOException("The $tag release has no valid checksum")
                val apk = download(DownloadRequest("$RELEASES/download/$tag/$name", GITHUB_HOSTS, Checksum("SHA-256", sha256)), File(dir, name))
                try {
                    commit(context, apk)
                } finally {
                    dir.deleteRecursively()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(context, context.getString(R.string.update_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
        } finally {
            installing = false
        }
    }

    /** Hands the APK to Android; [UpdateInstallReceiver] shows its confirmation and any error. */
    private fun commit(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            // Skips the confirmation only when Ahoy installed itself last time; otherwise Android asks once.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("ahoy.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val status = PendingIntent.getBroadcast(
                context, sessionId, Intent(context, UpdateInstallReceiver::class.java),
                // Mutable: the installer adds the status extras.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(status.intentSender)
        }
    }
}

/** "v1.2.3" or "1.2.3" to the versionCode the build uses (major*1_000_000 + minor*1_000 + patch); null for "dev". */
internal fun versionCode(version: String): Int? =
    Regex("""^v?(\d+)\.(\d+)\.(\d+)$""").find(version)?.destructured?.let { (a, b, c) -> a.toInt() * 1_000_000 + b.toInt() * 1_000 + c.toInt() }

/** The hash from a `sha256sum` line ("<hex>  ahoy-v1.1.0.apk"). */
internal fun sha256From(line: String): String? =
    line.trim().substringBefore(' ').lowercase().takeIf { it.matches(Regex("[0-9a-f]{64}")) }

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") // the typed overload is API 33+
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // Android restarts Ahoy on the new version
            else -> {
                val reason = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "?"
                Toast.makeText(context, context.getString(R.string.update_failed, reason), Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** "Ahoy 1.1.0 is available [Update]", on Songs and in Settings, once [AppUpdate.check] found a newer release. */
@Composable
internal fun UpdateBanner(modifier: Modifier = Modifier) {
    val tag = AppUpdate.available ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Card(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.update_available, tag.removePrefix("v")), Modifier.weight(1f))
            TextButton(enabled = !AppUpdate.installing, onClick = { scope.launch { AppUpdate.install(context) } }) {
                Text(stringResource(if (AppUpdate.installing) R.string.updating else R.string.update_app))
            }
        }
    }
}
