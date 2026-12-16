package `in`.schlk.ahoy.importer.free

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val MAX_JSON_BYTES = 8 * 1024 * 1024

fun getJson(url: String, allowedHosts: Set<String>, headers: Map<String, String> = emptyMap()): String {
    var current = URL(url)
    repeat(6) {
        require(current.protocol == "https") { "JSON API must use HTTPS" }
        val host = current.host.lowercase()
        require(allowedHosts.any { allowed -> if (allowed.startsWith('.')) host.endsWith(allowed) else host == allowed }) {
            "JSON API host is not allowed: $host"
        }
        val connection = (current.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
        }
        try {
            val status = connection.responseCode
            if (status in 301..308 && status != 304) {
                val location = connection.getHeaderField("Location") ?: throw IOException("Redirect without Location")
                current = URL(current, location)
                return@repeat
            }
            if (status !in 200..299) throw IOException("HTTP $status from ${current.host}")
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val out = ByteArrayOutputStream()
            stream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_JSON_BYTES) throw IOException("JSON response is too large")
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            connection.disconnect()
        }
    }
    throw IOException("Too many redirects")
}
