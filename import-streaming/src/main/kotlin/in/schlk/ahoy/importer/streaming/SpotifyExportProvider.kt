package `in`.schlk.ahoy.importer.streaming

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

private const val MAX_JSON_BYTES = 64 * 1024 * 1024
private const val MAX_ZIP_JSON_BYTES = 128 * 1024 * 1024

/** Spotify account-data Playlist*.json and YourLibrary.json, directly or from the export ZIP. */
class SpotifyExportProvider : ExportPlaylistProvider() {
    override val id = ProviderId.SPOTIFY

    override fun parse(file: File): List<ParsedPlaylist> = when (file.extension.lowercase()) {
        "zip" -> parseZip(file)
        "json" -> {
            require(file.length() <= MAX_JSON_BYTES) { "Spotify JSON is too large" }
            parseSpotifyJson(file.readText())
        }
        else -> throw IllegalArgumentException("Spotify export must be .json or .zip")
    }

    private fun parseZip(file: File): List<ParsedPlaylist> {
        val playlists = mutableListOf<ParsedPlaylist>()
        var totalBytes = 0
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.substringAfterLast('/').lowercase()
                val wanted = name == "yourlibrary.json" || (name.startsWith("playlist") && name.endsWith(".json"))
                if (!wanted) continue
                val bytes = readZipEntry(zip)
                totalBytes += bytes.size
                require(totalBytes <= MAX_ZIP_JSON_BYTES) { "Spotify ZIP contains too much JSON" }
                playlists += parseSpotifyJson(bytes.toString(Charsets.UTF_8))
            }
        }
        require(playlists.isNotEmpty()) { "ZIP has no Playlist*.json or YourLibrary.json" }
        return playlists
    }

    private fun parseSpotifyJson(text: String): List<ParsedPlaylist> {
        val trimmed = text.removePrefix("\uFEFF").trim()
        if (trimmed.startsWith('[')) return parsePlaylistArray(JSONArray(trimmed))
        val root = JSONObject(trimmed)
        root.optJSONArray("playlists")?.let { return parsePlaylistArray(it) }
        root.optJSONArray("tracks")?.let { tracks ->
            val parsed = tracks.mapNotNull { index ->
                val value = tracks.optJSONObject(index) ?: return@mapNotNull null
                spotifyTrack(value, library = true)
            }
            return listOf(ParsedPlaylist("Your Library", parsed))
        }
        throw IllegalArgumentException("JSON is not a Spotify playlist or library export")
    }

    private fun parsePlaylistArray(playlists: JSONArray): List<ParsedPlaylist> = playlists.mapNotNull { index ->
        val playlist = playlists.optJSONObject(index) ?: return@mapNotNull null
        val items = playlist.optJSONArray("items")
        val tracks = items?.mapNotNull { itemIndex ->
            items.optJSONObject(itemIndex)?.optJSONObject("track")?.let { spotifyTrack(it, library = false) }
        }.orEmpty()
        ParsedPlaylist(playlist.text("name") ?: "Spotify playlist", tracks)
    }

    private fun spotifyTrack(value: JSONObject, library: Boolean): RemoteTrack? {
        val title = value.text(if (library) "track" else "trackName") ?: return null
        val artist = value.text(if (library) "artist" else "artistName")
        val album = value.text(if (library) "album" else "albumName")
        val uri = value.text(if (library) "uri" else "trackUri")
        return RemoteTrack(
            title = title,
            artists = listOfNotNull(artist),
            album = album,
            durationMs = null,
            isrc = null,
            remoteId = uri,
            pageUrl = uri?.let(::spotifyPageUrl),
        )
    }
}

private fun JSONObject.text(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name).trim().ifEmpty { null }
}

private fun spotifyPageUrl(uri: String) = when {
    uri.startsWith("https://open.spotify.com/") -> uri
    uri.startsWith("spotify:track:") -> "https://open.spotify.com/track/" + uri.substringAfterLast(':')
    else -> null
}

private fun readZipEntry(zip: ZipInputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = zip.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        out.write(buffer, 0, read)
        require(out.size() <= MAX_JSON_BYTES) { "Spotify ZIP JSON entry is too large" }
    }
    return out.toByteArray()
}

private inline fun <T> JSONArray.mapNotNull(transform: (Int) -> T?): List<T> {
    val out = mutableListOf<T>()
    for (index in 0 until length()) transform(index)?.let(out::add)
    return out
}
