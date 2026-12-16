package `in`.schlk.ahoy.library

import java.text.Normalizer
import kotlin.math.abs

/**
 * Duplicate matching (spec: Duplicate detection). Every threshold lives here.
 * Tuned against the 15-pair set in DuplicatesTest; TODO grow it to 200 pairs and retune.
 */
object DuplicateRules {
    const val TITLE = 0.92
    const val ARTIST = 0.90
    const val LENGTH_MS = 3_000L
    val VERSION_WORDS = setOf("live", "remix", "acoustic", "instrumental", "demo", "remaster", "remastered")
    val NOISE = Regex("""\b(official( music)? (video|audio)|official|lyrics?( video)?|video|audio|hq|hd|\d{3} ?kbps)\b""")
}

enum class DuplicateLabel { IDENTICAL, LIKELY, SIMILAR }

data class DuplicatePair(val a: Song, val b: Song, val label: DuplicateLabel)

data class WantedTrack(
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long?,
    val isrc: String?,
    val source: String? = null,
    val remoteId: String? = null,
    val pageUrl: String? = null,
)

data class Match(val status: Status, val song: Song? = null) {
    enum class Status { MATCHED, UNCERTAIN, MISSING }
}

private data class TrackCandidate(
    val song: Song,
    val label: DuplicateLabel,
    val titleScore: Double,
    val artistScore: Double,
    val durationDifference: Long,
)

/** Matches an imported track to a present song, preferring ISRC over fuzzy metadata. */
fun matchTrack(want: WantedTrack, songs: List<Song>): Match {
    val present = songs.filter { it.state == SongState.PRESENT }
    val wantedIsrc = want.isrc?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    if (wantedIsrc != null) {
        present.firstOrNull { it.isrc?.trim()?.uppercase() == wantedIsrc }
            ?.let { return Match(Match.Status.MATCHED, it) }
    }
    if (normalise(want.title).text.isEmpty()) return Match(Match.Status.MISSING)

    val candidates = present.mapNotNull { song ->
        // Account exports have no duration: in that case title, artist and version decide the match.
        val wantedDuration = want.durationMs ?: song.durationMs
        val wanted = Song(
            id = "wanted", fileName = "", size = 0, mtime = 0, sha256 = "wanted",
            title = want.title, artist = want.artist, album = want.album.orEmpty(),
            durationMs = wantedDuration, isrc = want.isrc, format = "", addedAt = 0,
        )
        val label = labelMetadata(wanted, song) ?: return@mapNotNull null
        TrackCandidate(
            song = song,
            label = label,
            titleScore = jaroWinkler(normalise(want.title).text, normalise(song.title).text),
            artistScore = jaroWinkler(normalise(want.artist).text, normalise(song.artist).text),
            durationDifference = want.durationMs?.let { abs(it - song.durationMs) } ?: 0,
        )
    }.sortedWith(
        compareByDescending<TrackCandidate> { it.label == DuplicateLabel.LIKELY || it.label == DuplicateLabel.IDENTICAL }
            .thenByDescending { it.titleScore }
            .thenByDescending { it.artistScore }
            .thenBy { it.durationDifference }
            .thenBy { it.song.id }
    )
    val best = candidates.firstOrNull() ?: return Match(Match.Status.MISSING)
    return when (best.label) {
        DuplicateLabel.IDENTICAL, DuplicateLabel.LIKELY -> Match(Match.Status.MATCHED, best.song)
        DuplicateLabel.SIMILAR -> Match(Match.Status.UNCERTAIN, best.song)
    }
}

/** Normalised title or artist: plain words, plus the version words pulled out. */
data class Normal(val text: String, val versions: Set<String>)

fun normalise(raw: String): Normal {
    var s = Normalizer.normalize(raw, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()
    s = s.replace(Regex("""^\s*\d{1,3}\s*[-._)]\s*"""), "") // "03 - Title", "3. Title"
    s = s.replace(Regex("""[(\[]?\b(feat|ft|featuring)\b\.?[^)\]]*[)\]]?"""), " ")
    s = s.replace(DuplicateRules.NOISE, " ")
    val words = s.replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim().split(' ').filter { it.isNotEmpty() }
    val versions = words.filter { it in DuplicateRules.VERSION_WORDS }.map { if (it == "remastered") "remaster" else it }.toSet()
    return Normal(words.filter { it !in DuplicateRules.VERSION_WORDS }.joinToString(" "), versions)
}

fun jaroWinkler(a: String, b: String): Double {
    if (a == b) return 1.0
    if (a.isEmpty() || b.isEmpty()) return 0.0
    val window = maxOf(0, maxOf(a.length, b.length) / 2 - 1)
    val aHit = BooleanArray(a.length)
    val bHit = BooleanArray(b.length)
    var matches = 0
    for (i in a.indices) {
        for (j in maxOf(0, i - window)..minOf(b.length - 1, i + window)) {
            if (!bHit[j] && a[i] == b[j]) { aHit[i] = true; bHit[j] = true; matches++; break }
        }
    }
    if (matches == 0) return 0.0
    var t = 0
    var k = 0
    for (i in a.indices) if (aHit[i]) {
        while (!bHit[k]) k++
        if (a[i] != b[k]) t++
        k++
    }
    val m = matches.toDouble()
    val jaro = (m / a.length + m / b.length + (m - t / 2.0) / m) / 3
    val prefix = a.zip(b).take(4).takeWhile { it.first == it.second }.size
    return jaro + prefix * 0.1 * (1 - jaro)
}

fun labelPair(a: Song, b: Song): DuplicateLabel? {
    if (a.sha256 == b.sha256) return DuplicateLabel.IDENTICAL
    return labelMetadata(a, b)
}

private fun labelMetadata(a: Song, b: Song): DuplicateLabel? {
    val ta = normalise(a.title)
    val tb = normalise(b.title)
    if (jaroWinkler(ta.text, tb.text) < DuplicateRules.TITLE) return null
    val aa = normalise(a.artist).text
    val ab = normalise(b.artist).text
    val sameArtist = aa.isNotEmpty() && ab.isNotEmpty() && jaroWinkler(aa, ab) >= DuplicateRules.ARTIST
    val bothArtists = aa.isNotEmpty() && ab.isNotEmpty()
    if (bothArtists && !sameArtist) return null // same title, different artist: a cover, not a duplicate
    val sameLength = kotlin.math.abs(a.durationMs - b.durationMs) <= DuplicateRules.LENGTH_MS
    return if (sameArtist && sameLength && ta.versions == tb.versions) DuplicateLabel.LIKELY else DuplicateLabel.SIMILAR
}

/** Compares only songs sharing a title word or the first three letters, so 5,000 songs stay fast. */
fun findDuplicates(songs: List<Song>): List<DuplicatePair> {
    val buckets = HashMap<String, MutableList<Int>>()
    songs.forEachIndexed { i, s ->
        val t = normalise(s.title).text
        val keys = t.split(' ').filter { it.length >= 3 }.toMutableSet()
        if (t.length >= 3) keys += "^" + t.take(3)
        keys += "#" + s.sha256
        for (k in keys) buckets.getOrPut(k) { mutableListOf() } += i
    }
    val seen = HashSet<Long>()
    val out = mutableListOf<DuplicatePair>()
    // ponytail: a very common title word makes one big bucket (n² inside it); cap or drop stop words if 5k-song timing fails.
    for (ids in buckets.values) for (x in ids.indices) for (y in x + 1 until ids.size) {
        val i = ids[x]; val j = ids[y]
        if (!seen.add(i.toLong() * songs.size + j)) continue
        labelPair(songs[i], songs[j])?.let { out += DuplicatePair(songs[i], songs[j], it) }
    }
    return out.sortedBy { it.label }
}
