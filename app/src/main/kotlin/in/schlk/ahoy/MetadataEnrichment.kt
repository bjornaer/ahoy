package `in`.schlk.ahoy

import android.content.Context
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import `in`.schlk.ahoy.importer.free.getJson
import `in`.schlk.ahoy.importer.streaming.SecretStore
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

private data class EnrichedMetadata(
    val title: String,
    val artist: String,
    val album: String,
    val artUrl: String? = null,
    val artHosts: Set<String> = emptySet(),
)

/** Best effort only: provider failures never turn a completed download into a failed one. */
internal suspend fun enrichDownloadedSong(
    context: Context,
    library: Library,
    songId: String,
    wantedTitle: String,
    wantedArtist: String,
    isrc: String?,
) = withContext(Dispatchers.IO) {
    val secrets = SecretStore(context, "metadata_credentials")
    var metadata = EnrichedMetadata(wantedTitle, wantedArtist, "")
    var artworkSaved = false
    val providers: List<suspend () -> EnrichedMetadata?> = listOf(
        { musicBrainz(wantedTitle, wantedArtist, isrc) },
        { audioDb(secrets, wantedTitle, wantedArtist) },
        { lastFm(secrets, wantedTitle, wantedArtist) },
    )
    for (provider in providers) {
        val result = runCatching { provider() }.getOrNull() ?: continue
        metadata = metadata.copy(
            title = result.title.ifBlank { metadata.title },
            artist = result.artist.ifBlank { metadata.artist },
            album = result.album.ifBlank { metadata.album },
        )
        val artUrl = result.artUrl
        if (!artworkSaved && artUrl != null) {
            artworkSaved = runCatching { saveArtwork(context, songId, artUrl, result.artHosts) }.getOrDefault(false)
        }
        if (!artworkSaved) {
            val fallback = runCatching { musicBrainzReleaseGroupArt(metadata.title, metadata.artist) }.getOrNull()
            if (fallback != null) {
                artworkSaved = runCatching { saveArtwork(context, songId, fallback.first, fallback.second) }.getOrDefault(false)
            }
        }
        if (artworkSaved && metadata.title.isNotBlank() && metadata.artist.isNotBlank()) break
    }
    runCatching { library.updateSongMetadata(songId, metadata.title, metadata.artist, metadata.album) }
}

private fun musicBrainz(title: String, artist: String, isrc: String?): EnrichedMetadata? {
    val query = if (!isrc.isNullOrBlank()) "isrc:$isrc" else "recording:\"${title.cleanQuery()}\" AND artist:\"${artist.cleanQuery()}\""
    val raw = getJson(
        "https://musicbrainz.org/ws/2/recording/?query=${query.url()}&fmt=json&limit=1",
        setOf("musicbrainz.org"),
        mapOf("User-Agent" to "Ahoy/1.0 (https://github.com/bjornaer/ahoy)"),
    )
    val recording = JSONObject(raw).optJSONArray("recordings")?.optJSONObject(0) ?: return null
    val release = recording.optJSONArray("releases")?.optJSONObject(0)
    return EnrichedMetadata(
        title = recording.text("title").orEmpty(),
        artist = recording.optJSONArray("artist-credit")?.optJSONObject(0)?.text("name").orEmpty(),
        album = if (release.isCompilation()) "" else release?.text("title").orEmpty(),
        artUrl = release?.text("id")?.let { "https://coverartarchive.org/release/$it/front-250" },
        artHosts = setOf("coverartarchive.org", ".archive.org"),
    )
}

private fun JSONObject?.isCompilation(): Boolean = this?.optJSONObject("release-group")?.optJSONArray("secondary-types")?.let { types ->
    (0 until types.length()).any { types.getString(it) == "Compilation" }
} ?: false

private suspend fun musicBrainzReleaseGroupArt(title: String, artist: String): Pair<String, Set<String>>? {
    delay(1_000) // MusicBrainz asks clients to stay at or below one request per second
    val raw = getJson(
        "https://musicbrainz.org/ws/2/release-group/?query=releasegroup:%22${title.cleanQuery()}%22%20AND%20artist:%22${artist.cleanQuery()}%22&fmt=json&limit=5",
        setOf("musicbrainz.org"),
        mapOf("User-Agent" to "Ahoy/1.0 (https://github.com/bjornaer/ahoy)"),
    )
    val groups = JSONObject(raw).optJSONArray("release-groups") ?: return null
    for (index in 0 until groups.length()) {
        val group = groups.optJSONObject(index) ?: continue
        val compilation = group.optJSONArray("secondary-types")?.let { types ->
            (0 until types.length()).any { types.getString(it) == "Compilation" }
        } ?: false
        if (compilation) continue
        val id = group.text("id") ?: continue
        return "https://coverartarchive.org/release-group/$id/front-250" to setOf("coverartarchive.org", ".archive.org")
    }
    return null
}

private fun audioDb(secrets: SecretStore, title: String, artist: String): EnrichedMetadata? {
    val key = secrets.get("audiodb_api_key") ?: return null
    val raw = getJson(
        "https://www.theaudiodb.com/api/v1/json/${key.url()}/searchtrack.php?t=${title.url()}&a=${artist.url()}",
        setOf("www.theaudiodb.com"),
    )
    val track = JSONObject(raw).optJSONArray("track")?.optJSONObject(0) ?: return null
    val art = listOf("strTrackThumb", "strAlbumThumb", "strArtistThumb").firstNotNullOfOrNull { track.text(it) }
    return EnrichedMetadata(
        title = track.text("strTrack").orEmpty(),
        artist = track.text("strArtist").orEmpty(),
        album = track.text("strAlbum").orEmpty(),
        artUrl = art,
        artHosts = setOf(".theaudiodb.com"),
    )
}

private fun lastFm(secrets: SecretStore, title: String, artist: String): EnrichedMetadata? {
    val key = secrets.get("lastfm_api_key") ?: return null
    val raw = getJson(
        "https://ws.audioscrobbler.com/2.0/?method=track.getInfo&api_key=${key.url()}&artist=${artist.url()}&track=${title.url()}&format=json",
        setOf("ws.audioscrobbler.com"),
    )
    val track = JSONObject(raw).optJSONObject("track") ?: return null
    val album = track.optJSONObject("album")
    val images = album?.optJSONArray("image")
    val art = images?.let { items ->
        (items.length() - 1 downTo 0).firstNotNullOfOrNull { items.optJSONObject(it)?.text("#text") }
    }
    return EnrichedMetadata(
        title = track.text("name").orEmpty(),
        artist = track.optJSONObject("artist")?.text("name").orEmpty(),
        album = album?.text("title").orEmpty(),
        artUrl = art,
        artHosts = setOf("lastfm.freetls.fastly.net"),
    )
}

private suspend fun saveArtwork(context: Context, songId: String, url: String, hosts: Set<String>): Boolean {
    val part = File(context.cacheDir, "art-$songId.part")
    download(DownloadRequest(url, hosts), part)
    val signature = part.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
    val jpeg = signature[0] == 0xFF.toByte() && signature[1] == 0xD8.toByte()
    val png = signature.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    if (!jpeg && !png) {
        part.delete()
        return false
    }
    val directory = File(context.filesDir, "art").apply { mkdirs() }
    val output = File(directory, songId)
    output.delete()
    return part.renameTo(output)
}

private fun JSONObject.text(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name).trim().ifEmpty { null }
}

private fun String.url() = URLEncoder.encode(this, "UTF-8")
private fun String.cleanQuery() = replace('"', ' ')
