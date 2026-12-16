package `in`.schlk.ahoy.importer.free

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest

private val JAMENDO_HOSTS = setOf(".jamendo.com")
private const val CACHE_MS = 24L * 60 * 60 * 1000

class JamendoSource(
    private val clientId: () -> String?,
    private val cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val fetch: (String) -> String = { getJson(it, JAMENDO_HOSTS) },
) : FreeMusicSource {
    override val id = SourceId.JAMENDO

    override suspend fun search(query: String, page: Int): List<FreeTrack> = withContext(Dispatchers.IO) {
        val id = clientId()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Optional: add a Jamendo client ID in Settings to enable more free-music results")
        require(query.isNotBlank()) { "Type a search" }
        val safePage = page.coerceAtLeast(1)
        val cache = File(cacheDir, "jamendo-${hash("$query|$safePage")}.json")
        readCache(cache)?.let { return@withContext parseResults(it) }

        val url = "https://api.jamendo.com/v3.0/tracks/?client_id=${encode(id)}" +
            "&format=json&limit=20&offset=${(safePage - 1) * 20}&search=${encode(query)}&include=licenses"
        val raw = fetch(url)
        parseResults(raw) // validate before caching
        cacheDir.mkdirs()
        val temporary = File(cache.parentFile, "${cache.name}.tmp")
        temporary.writeText("${now()}\n$raw")
        if (!temporary.renameTo(cache)) {
            temporary.delete()
            cache.writeText("${now()}\n$raw")
        }
        parseResults(raw)
    }

    override suspend fun files(track: FreeTrack): List<FreeFile> = track.files

    private fun readCache(file: File): String? {
        if (!file.isFile) return null
        return try {
            val text = file.readText()
            val timestamp = text.substringBefore('\n').toLong()
            if (now() - timestamp > CACHE_MS) {
                file.delete()
                null
            } else {
                text.substringAfter('\n')
            }
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    private fun parseResults(raw: String): List<FreeTrack> {
        val results = JSONObject(raw).getJSONArray("results")
        return (0 until results.length()).mapNotNull { index ->
            val value = results.optJSONObject(index) ?: return@mapNotNull null
            val remoteId = value.text("id") ?: return@mapNotNull null
            val title = value.text("name") ?: return@mapNotNull null
            val downloadUrl = value.text("audiodownload")
            val allowed = value.optBoolean("audiodownload_allowed") && !downloadUrl.isNullOrEmpty()
            val preview = value.text("audio") ?: if (allowed) downloadUrl else null
            FreeTrack(
                remoteId = remoteId,
                source = SourceId.JAMENDO,
                title = title,
                artist = value.text("artist_name").orEmpty(),
                album = value.text("album_name"),
                durationMs = value.optLong("duration").takeIf { it > 0 }?.let { it * 1000 },
                pageUrl = value.text("shareurl") ?: "https://www.jamendo.com/track/$remoteId",
                licenceUrl = value.text("license_ccurl"),
                termsNote = null,
                downloadable = allowed,
                files = if (allowed) listOf(FreeFile(
                    url = downloadUrl!!,
                    format = AudioFormat.MP3,
                    sizeBytes = null,
                    sha1 = null,
                    title = title,
                    durationMs = value.optLong("duration").takeIf { it > 0 }?.let { it * 1000 },
                )) else emptyList(),
                previewUrl = preview,
            )
        }
    }
}

private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    .joinToString("") { "%02x".format(it) }.take(32)

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
