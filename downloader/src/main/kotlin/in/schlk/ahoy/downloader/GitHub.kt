package `in`.schlk.ahoy.downloader

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Hosts a GitHub release and its asset redirects live on. */
val GITHUB_HOSTS = setOf("github.com", ".githubusercontent.com")

/**
 * The tag of the latest (non-prerelease) release under [releases], e.g. "https://github.com/owner/repo/releases".
 * GitHub answers /releases/latest with a redirect to /releases/tag/<tag>; no API token or rate limit involved.
 * Blocking: call it off the main thread.
 */
fun latestGitHubRelease(releases: String): String {
    val conn = (URL("$releases/latest").openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 15_000
    }
    try {
        val location = conn.getHeaderField("Location")
        if (conn.responseCode !in 301..308 || location == null) throw IOException("GitHub did not say which release is latest (HTTP ${conn.responseCode})")
        val tag = URL(URL("$releases/latest"), location)
        if (tag.host != "github.com") throw IOException("Unexpected release host ${tag.host}")
        return tag.path.substringAfter("/releases/tag/", "").ifEmpty { throw IOException("Unexpected release link $location") }
    } finally {
        conn.disconnect()
    }
}
