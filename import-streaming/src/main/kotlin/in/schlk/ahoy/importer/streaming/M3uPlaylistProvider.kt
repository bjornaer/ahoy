package `in`.schlk.ahoy.importer.streaming

import java.io.File

/** Reads metadata only. Paths and URLs in an M3U are never opened or downloaded. */
class M3uPlaylistProvider : ExportPlaylistProvider() {
    override val id = ProviderId.FILE

    private data class ExtInfo(val durationMs: Long?, val label: String)

    override fun parse(file: File): List<ParsedPlaylist> {
        val tracks = mutableListOf<RemoteTrack>()
        var pending: ExtInfo? = null
        for ((index, rawLine) in file.readLines().withIndex()) {
            val line = rawLine.removePrefix(if (index == 0) "\uFEFF" else "").trim()
            if (line.isEmpty()) continue
            val ext = EXTINF.matchEntire(line)
            if (ext != null) {
                val seconds = ext.groupValues[1].toDoubleOrNull()
                pending = ExtInfo(
                    durationMs = seconds?.takeIf { it >= 0 }?.let { (it * 1000).toLong() },
                    label = ext.groupValues[2].trim(),
                )
                continue
            }
            if (line.startsWith("# missing:", ignoreCase = true)) {
                tracks += metadataTrack(line.substringAfter(':').trim(), null)
                pending = null
                continue
            }
            if (line.startsWith('#')) continue

            val info = pending
            pending = null
            val fallback = line.substringAfterLast('/').substringAfterLast('\\')
                .substringBefore('?').substringBefore('#')
            val label = info?.label ?: File(fallback).nameWithoutExtension
            tracks += metadataTrack(label, info?.durationMs)
        }
        return listOf(ParsedPlaylist(file.nameWithoutExtension, tracks))
    }
}

private val EXTINF = Regex("""#EXTINF:\s*(-?\d+(?:\.\d+)?)\s*,(.*)""", RegexOption.IGNORE_CASE)

private fun metadataTrack(label: String, durationMs: Long?): RemoteTrack {
    val split = label.indexOf(" - ")
    val artist = if (split >= 0) label.substring(0, split).trim() else ""
    val title = if (split >= 0) label.substring(split + 3).trim() else label.trim()
    return RemoteTrack(
        title = title,
        artists = if (artist.isEmpty()) emptyList() else listOf(artist),
        album = null,
        durationMs = durationMs,
        isrc = null,
    )
}
