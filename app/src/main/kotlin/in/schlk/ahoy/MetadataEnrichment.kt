package `in`.schlk.ahoy

import android.content.Context
import android.util.Log
import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import `in`.schlk.ahoy.importer.free.getJson
import `in`.schlk.ahoy.importer.streaming.SecretStore
import `in`.schlk.ahoy.library.DuplicateRules
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Song
import `in`.schlk.ahoy.library.jaroWinkler
import `in`.schlk.ahoy.library.normalise
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder

private const val VERSION_HINT = """(remaster(ed)?|mix|mono|stereo|live|version|edit|deluxe|anniversary|single|bonus|demo|acoustic|\d{4})"""
private val TRAILING_VERSION = Regex("""\s+-\s+[^-]*\b$VERSION_HINT\b[^-]*$""", RegexOption.IGNORE_CASE)
// Brackets also hold upload noise from YouTube titles: "(Official Video)", "[HD]".
private val BRACKETED_VERSION = Regex("""\s*[(\[][^)\]]*\b($VERSION_HINT|official|video|audio|lyrics?|hd|hq|4k)\b[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)

/**
 * The title to search providers with: streaming services append the edition ("Blackbird - Remastered 2009",
 * "Landslide (Live)"), and MusicBrainz finds no recording under that name. Only for searching; the stored title keeps it.
 */
internal fun searchTitle(title: String): String {
    // File-name titles: "2021-01-03_6_Lully,_Lullay" and "06 - Vienna" search as "Lully, Lullay" and "Vienna".
    // A bare leading number stays ("99 Luftballons"); it only goes after a date or before ". " / " - ".
    val words = title.replace('_', ' ').replace(DATE_AND_TRACK, "").replace(TRACK_NUMBER, "")
    return words.replace(TRAILING_VERSION, "").replace(BRACKETED_VERSION, "").trim().ifEmpty { title.trim() }
}

private val DATE_AND_TRACK = Regex("""^\s*\d{4}-\d{2}-\d{2}\s+(\d{1,3}\s+)?""")
private val TRACK_NUMBER = Regex("""^\s*\d{1,3}\s*[.-]\s+""")

/** One provider's answer for a song. Enrichment takes each provider's first; the picker shows several. */
internal data class MetadataCandidate(
    val provider: String,
    val title: String,
    val artist: String,
    val album: String,
    val artUrl: String? = null,
    val artHosts: Set<String> = emptySet(),
)

/**
 * Up to [perProvider] candidates from MusicBrainz, plus TheAudioDB and Last.fm when their keys are set,
 * and MusicBrainz's album-level cover, which exists more often than a recording's own release cover.
 * A provider that fails or has no key is simply absent from the list.
 */
internal suspend fun findMetadataCandidates(context: Context, title: String, artist: String, isrc: String?, perProvider: Int = 3): List<MetadataCandidate> =
    withContext(Dispatchers.IO) {
        val secrets = SecretStore(context, "metadata_credentials")
        buildList {
            addAll(runCatching { musicBrainz(title, artist, isrc, perProvider) }.onFailure { Log.w("Ahoy", "metadata lookup failed", it) }.getOrDefault(emptyList()))
            addAll(runCatching { audioDb(secrets, title, artist, perProvider) }.onFailure { Log.w("Ahoy", "metadata lookup failed", it) }.getOrDefault(emptyList()))
            addAll(runCatching { lastFm(secrets, title, artist) }.onFailure { Log.w("Ahoy", "metadata lookup failed", it) }.getOrDefault(emptyList()))
            runCatching { musicBrainzReleaseGroupArt(title, artist) }.onFailure { Log.w("Ahoy", "metadata lookup failed", it) }.getOrNull()?.let { (url, hosts) ->
                add(MetadataCandidate("MusicBrainz", "", "", "", url, hosts))
            }
        }
    }

/** Best effort only: provider failures never turn a completed download into a failed one. */
internal suspend fun enrichDownloadedSong(
    context: Context,
    library: Library,
    songId: String,
    wantedTitle: String,
    wantedArtist: String,
    isrc: String?,
    spotifyTrackUri: String? = null,
) = withContext(Dispatchers.IO) {
    val secrets = SecretStore(context, "metadata_credentials")
    var metadata = MetadataCandidate("", wantedTitle, wantedArtist, "")
    // Spotify's own cover for the exact track beats any search match.
    var artworkSaved = spotifyTrackUri != null && runCatching { spotifyCover(spotifyTrackUri) }.getOrNull()
        ?.let { url -> runCatching { saveArtwork(context, songId, url, SPOTIFY_IMAGE_HOSTS) }.getOrDefault(false) } == true
    val query = searchTitle(wantedTitle)
    val providers: List<suspend () -> MetadataCandidate?> = listOf(
        { musicBrainz(query, wantedArtist, isrc, 1).firstOrNull() },
        { audioDb(secrets, query, wantedArtist, 1).firstOrNull() },
        { lastFm(secrets, query, wantedArtist).firstOrNull() },
    )
    for (provider in providers) {
        val result = runCatching { provider() }.getOrNull() ?: continue
        metadata = metadata.copy(
            // "Blackbird" for "Blackbird - Remastered 2009" is the same song: keep the edition; the picker can drop it.
            title = result.title.takeUnless { it.isBlank() || it.equals(query, ignoreCase = true) } ?: metadata.title,
            artist = result.artist.ifBlank { metadata.artist },
            album = result.album.ifBlank { metadata.album },
        )
        val artUrl = result.artUrl
        if (!artworkSaved && artUrl != null) {
            artworkSaved = runCatching { saveArtwork(context, songId, artUrl, result.artHosts) }.getOrDefault(false)
        }
        if (!artworkSaved) {
            val fallback = runCatching { musicBrainzReleaseGroupArt(searchTitle(metadata.title), metadata.artist) }.getOrNull()
            if (fallback != null) {
                artworkSaved = runCatching { saveArtwork(context, songId, fallback.first, fallback.second) }.getOrDefault(false)
            }
        }
        if (artworkSaved && metadata.title.isNotBlank() && metadata.artist.isNotBlank()) break
    }
    runCatching { library.updateSongMetadata(songId, metadata.title, metadata.artist, metadata.album) }
}

/**
 * The Cover Art Archive redirects to archive.org, which redirects to a numbered *.archive.org server.
 * Without the bare "archive.org" entry every cover was refused at the second hop.
 */
private val COVER_ART_HOSTS = setOf("coverartarchive.org", "archive.org", ".archive.org")

private val musicBrainzGate = Mutex()
private var musicBrainzLast = 0L

/**
 * MusicBrainz allows about one request a second per IP and answers 503 above that. Downloads finishing
 * together and the picker share this gate, so they queue instead of failing; a 503 that still slips
 * through (another device on the same network) gets two slower retries.
 */
private suspend fun musicBrainzJson(url: String): String = musicBrainzGate.withLock { throttledMusicBrainz(url) }

private suspend fun throttledMusicBrainz(url: String): String {
    val headers = mapOf("User-Agent" to "Ahoy/1.0 (https://github.com/bjornaer/ahoy)")
    var attempt = 0
    while (true) {
        delay((musicBrainzLast + 1_100 - System.currentTimeMillis()).coerceAtLeast(0))
        musicBrainzLast = System.currentTimeMillis()
        try {
            return getJson(url, setOf("musicbrainz.org"), headers)
        } catch (e: IOException) {
            if (++attempt > 2 || e.message?.startsWith("HTTP 503") != true) throw e
            delay(attempt * 2_000L)
        }
    }
}

private suspend fun musicBrainz(title: String, artist: String, isrc: String?, limit: Int): List<MetadataCandidate> {
    val query = if (!isrc.isNullOrBlank()) "isrc:$isrc" else "recording:\"${title.cleanQuery()}\" AND artist:\"${artist.cleanQuery()}\""
    return musicBrainzCandidates(musicBrainzJson("https://musicbrainz.org/ws/2/recording/?query=${query.url()}&fmt=json&limit=25"), limit)
}

internal fun musicBrainzCandidates(raw: String, limit: Int): List<MetadataCandidate> {
    val recordings = JSONObject(raw).optJSONArray("recordings") ?: return emptyList()
    // Search relevance often ranks compilations and live sets above the studio album (and the order shifts
    // between requests), so 25 are fetched in the one request and official studio releases go first.
    return (0 until recordings.length()).mapNotNull { recordings.optJSONObject(it) }
        .map { it to it.optJSONArray("releases").preferredRelease() }
        .sortedBy { (_, release) -> release.releaseRank() }
        .take(limit)
        .map { (recording, release) ->
            // The group's cover exists whenever any edition of the album has one; a single release often has none.
            val group = release?.optJSONObject("release-group")?.text("id")
            MetadataCandidate(
                provider = "MusicBrainz",
                title = recording.text("title").orEmpty(),
                artist = recording.optJSONArray("artist-credit")?.optJSONObject(0)?.text("name").orEmpty(),
                album = if (release == null || "Compilation" in release.secondaryTypes()) "" else release.text("title").orEmpty(),
                artUrl = group?.let { "https://coverartarchive.org/release-group/$it/front-250" }
                    ?: release?.text("id")?.let { "https://coverartarchive.org/release/$it/front-250" },
                artHosts = COVER_ART_HOSTS,
            )
        }
}

/**
 * An official plain album or single first, then any official release that isn't a compilation, then anything.
 * Bootlegs carry no release-group type, only status "Bootleg", so the status check matters.
 */
private fun JSONArray?.preferredRelease(): JSONObject? {
    val releases = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }
    return releases.minByOrNull { it.releaseRank() }
}

private fun JSONObject?.releaseRank(): Int = when {
    this == null -> 3
    optString("status") != "Official" -> 2
    secondaryTypes().isEmpty() -> 0
    "Compilation" !in secondaryTypes() -> 1
    else -> 2
}

private fun JSONObject.secondaryTypes(): List<String> =
    optJSONObject("release-group")?.optJSONArray("secondary-types")?.let { types -> (0 until types.length()).map(types::getString) }.orEmpty()

private suspend fun musicBrainzReleaseGroupArt(title: String, artist: String): Pair<String, Set<String>>? {
    val raw = musicBrainzJson(
        "https://musicbrainz.org/ws/2/release-group/?query=releasegroup:%22${title.cleanQuery()}%22%20AND%20artist:%22${artist.cleanQuery()}%22&fmt=json&limit=5",
    )
    val groups = JSONObject(raw).optJSONArray("release-groups") ?: return null
    for (index in 0 until groups.length()) {
        val group = groups.optJSONObject(index) ?: continue
        val compilation = group.optJSONArray("secondary-types")?.let { types ->
            (0 until types.length()).any { types.getString(it) == "Compilation" }
        } ?: false
        if (compilation) continue
        // Search hits are fuzzy: take the group only if it is this song's single or an album of the same name by the same artist.
        val groupArtist = group.optJSONArray("artist-credit")?.optJSONObject(0)?.text("name").orEmpty()
        if (!sameName(group.text("title").orEmpty(), title, DuplicateRules.TITLE) || !sameName(groupArtist, artist, DuplicateRules.ARTIST)) continue
        val id = group.text("id") ?: continue
        return "https://coverartarchive.org/release-group/$id/front-250" to COVER_ART_HOSTS
    }
    return null
}

private fun audioDb(secrets: SecretStore, title: String, artist: String, limit: Int): List<MetadataCandidate> {
    val key = secrets.get("audiodb_api_key") ?: return emptyList()
    val raw = getJson(
        "https://www.theaudiodb.com/api/v1/json/${key.url()}/searchtrack.php?t=${title.url()}&a=${artist.url()}",
        setOf("www.theaudiodb.com"),
    )
    if (raw.isBlank()) return emptyList() // the free test key answers track searches with an empty body
    val tracks = JSONObject(raw).optJSONArray("track") ?: return emptyList()
    return (0 until minOf(tracks.length(), limit)).mapNotNull { index ->
        val track = tracks.optJSONObject(index) ?: return@mapNotNull null
        MetadataCandidate(
            provider = "TheAudioDB",
            title = track.text("strTrack").orEmpty(),
            artist = track.text("strArtist").orEmpty(),
            album = track.text("strAlbum").orEmpty(),
            artUrl = listOf("strTrackThumb", "strAlbumThumb", "strArtistThumb").firstNotNullOfOrNull { track.text(it) },
            artHosts = setOf(".theaudiodb.com"),
        )
    }
}

/** Last.fm's track.getInfo answers with one track, so this is a list of at most one. */
private fun lastFm(secrets: SecretStore, title: String, artist: String): List<MetadataCandidate> {
    val key = secrets.get("lastfm_api_key") ?: return emptyList()
    val raw = getJson(
        "https://ws.audioscrobbler.com/2.0/?method=track.getInfo&api_key=${key.url()}&artist=${artist.url()}&track=${title.url()}&format=json",
        setOf("ws.audioscrobbler.com"),
    )
    val track = JSONObject(raw).optJSONObject("track") ?: return emptyList()
    val album = track.optJSONObject("album")
    val images = album?.optJSONArray("image")
    val art = images?.let { items ->
        (items.length() - 1 downTo 0).firstNotNullOfOrNull { items.optJSONObject(it)?.text("#text") }
    }
    return listOf(MetadataCandidate(
        provider = "Last.fm",
        title = track.text("name").orEmpty(),
        artist = track.optJSONObject("artist")?.text("name").orEmpty(),
        album = album?.text("title").orEmpty(),
        artUrl = art,
        artHosts = setOf("lastfm.freetls.fastly.net"),
    ))
}

private val SPOTIFY_IMAGE_HOSTS = setOf(".spotifycdn.com", "i.scdn.co")

/** The album cover of a Spotify track from the public oEmbed endpoint, which needs no account. */
private fun spotifyCover(trackUri: String): String? {
    val id = Regex("""^spotify:track:([A-Za-z0-9]{22})$""").find(trackUri)?.groupValues?.get(1) ?: return null
    val raw = getJson("https://open.spotify.com/oembed?url=https://open.spotify.com/track/$id", setOf("open.spotify.com"))
    return JSONObject(raw).text("thumbnail_url")
}

private suspend fun saveArtwork(context: Context, songId: String, url: String, hosts: Set<String>): Boolean =
    fetchArtwork(url, hosts, artFile(context, songId))

/**
 * For a song that has no cover: the first MusicBrainz recording whose title and artist really match
 * (search results are fuzzy; a wrong cover is worse than none), else the album-level cover. Fills an
 * empty album from the same recording; never touches title or artist.
 */
internal suspend fun findMissingCover(context: Context, library: Library, song: Song): Boolean {
    val title = searchTitle(song.title)
    if (song.artist.isBlank() || artFile(context, song.id).isFile) return false
    val matches = runCatching { musicBrainz(title, song.artist, song.isrc, 5) }.getOrDefault(emptyList())
        .filter { sameName(it.title, title, DuplicateRules.TITLE) && sameName(it.artist, song.artist, DuplicateRules.ARTIST) }
    if (song.album.isBlank()) matches.firstOrNull { it.album.isNotBlank() }?.let { library.updateSongMetadata(song.id, "", "", it.album) }
    for (match in matches) {
        val url = match.artUrl ?: continue
        if (runCatching { saveArtwork(context, song.id, url, match.artHosts) }.getOrDefault(false)) return true
    }
    val (url, hosts) = runCatching { musicBrainzReleaseGroupArt(title, song.artist) }.getOrNull() ?: return false
    return runCatching { saveArtwork(context, song.id, url, hosts) }.getOrDefault(false)
}

private fun sameName(a: String, b: String, threshold: Double) = jaroWinkler(normalise(a).text, normalise(b).text) >= threshold

/** Where the player looks for a song's cover. */
internal fun artFile(context: Context, songId: String) = File(File(context.filesDir, "art").apply { mkdirs() }, songId)

/** Downloads cover art into [target], keeping it only if it really is a JPEG or PNG. */
internal suspend fun fetchArtwork(url: String, hosts: Set<String>, target: File): Boolean {
    val part = File(target.path + ".part").apply { delete() }
    download(DownloadRequest(url, hosts), part)
    val signature = part.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
    val jpeg = signature[0] == 0xFF.toByte() && signature[1] == 0xD8.toByte()
    val png = signature.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    if (!jpeg && !png) {
        part.delete()
        return false
    }
    target.delete()
    return part.renameTo(target)
}

private fun JSONObject.text(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name).trim().ifEmpty { null }
}

private fun String.url() = URLEncoder.encode(this, "UTF-8")
private fun String.cleanQuery() = replace('"', ' ')
