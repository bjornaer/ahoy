package `in`.schlk.ahoy.importer.free

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

private val ARCHIVE_HOSTS = setOf("archive.org", ".archive.org")

class InternetArchiveSource(
    private val fetch: (String) -> String = { getJson(it, ARCHIVE_HOSTS) },
) : FreeMusicSource {
    override val id = SourceId.INTERNET_ARCHIVE

    override suspend fun search(query: String, page: Int): List<FreeTrack> = withContext(Dispatchers.IO) {
        require(query.isNotBlank()) { "Type a search" }
        val q = encode("$query AND mediatype:audio AND (licenseurl:*creativecommons* OR licenseurl:*publicdomain*)")
        val fields = listOf("identifier", "title", "creator", "licenseurl", "collection")
            .joinToString("") { "&fl[]=${encode(it)}" }
        val url = "https://archive.org/advancedsearch.php?q=$q$fields&rows=20&page=${page.coerceAtLeast(1)}&output=json"
        val docs = JSONObject(fetch(url)).getJSONObject("response").getJSONArray("docs")
        (0 until docs.length()).mapNotNull { index ->
            val doc = docs.optJSONObject(index) ?: return@mapNotNull null
            val identifier = doc.text("identifier") ?: return@mapNotNull null
            val title = doc.text("title") ?: identifier
            val collections = doc.strings("collection")
            FreeTrack(
                remoteId = identifier,
                source = SourceId.INTERNET_ARCHIVE,
                title = title,
                artist = doc.strings("creator").joinToString(", "),
                album = null,
                durationMs = null,
                pageUrl = "https://archive.org/details/${pathSegment(identifier)}",
                licenceUrl = doc.text("licenseurl"),
                termsNote = if ("etree" in collections) "Live Music Archive: non-commercial use only." else null,
                downloadable = true,
                previewUrl = null,
            )
        }
    }

    override suspend fun files(track: FreeTrack): List<FreeFile> = withContext(Dispatchers.IO) {
        if (track.files.isNotEmpty()) return@withContext track.files
        val root = JSONObject(fetch("https://archive.org/metadata/${pathSegment(track.remoteId)}"))
        val files = root.optJSONArray("files") ?: return@withContext emptyList()
        (0 until files.length()).mapNotNull { index ->
            val file = files.optJSONObject(index) ?: return@mapNotNull null
            val name = file.text("name") ?: return@mapNotNull null
            val format = when (file.text("format")?.lowercase()) {
                "vbr mp3" -> AudioFormat.MP3
                "ogg vorbis" -> AudioFormat.OGG
                "flac" -> AudioFormat.FLAC
                else -> return@mapNotNull null
            }
            FreeFile(
                url = "https://archive.org/download/${pathSegment(track.remoteId)}/${path(name)}",
                format = format,
                sizeBytes = file.text("size")?.toLongOrNull(),
                sha1 = file.text("sha1"),
                // Archive files often carry their own title; the file name ("2019-05-12-sermon") is the last resort.
                title = file.text("title") ?: File(name).nameWithoutExtension,
                durationMs = parseArchiveLength(file.text("length")),
                trackNumber = Regex("""^(\d{1,3})[-_. ]""").find(File(name).name)?.groupValues?.get(1)?.toIntOrNull(),
            )
        }.sortedWith(compareBy<FreeFile> { it.trackNumber ?: Int.MAX_VALUE }.thenBy { it.title })
    }
}

private fun path(name: String) = name.split('/').joinToString("/") { pathSegment(it) }
private fun pathSegment(value: String) = encode(value).replace("+", "%20")
private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

internal fun parseArchiveLength(raw: String?): Long? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (':' !in value) return value.toDoubleOrNull()?.let { (it * 1000).toLong() }
    val parts = value.split(':').map { it.toDoubleOrNull() ?: return null }
    if (parts.size !in 2..3) return null
    return (parts.reduce { total, part -> total * 60 + part } * 1000).toLong()
}

internal fun JSONObject.text(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return when (val value = get(name)) {
        is String -> value.trim().ifEmpty { null }
        is JSONArray -> value.optString(0).trim().ifEmpty { null }
        else -> value.toString().trim().ifEmpty { null }
    }
}

internal fun JSONObject.strings(name: String): List<String> {
    if (!has(name) || isNull(name)) return emptyList()
    return when (val value = get(name)) {
        is JSONArray -> (0 until value.length()).mapNotNull { value.optString(it).trim().ifEmpty { null } }
        is String -> listOf(value)
        else -> listOf(value.toString())
    }
}
