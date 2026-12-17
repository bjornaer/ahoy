package `in`.schlk.ahoy.importer.streaming

import java.io.File

/** Exportify-style CSV. Plain numeric duration columns are milliseconds; mm:ss is accepted too. */
class CsvPlaylistProvider : ExportPlaylistProvider() {
    override val id = ProviderId.FILE

    override fun parse(file: File): List<ParsedPlaylist> {
        val rows = csvRows(file.readText())
        require(rows.isNotEmpty()) { "CSV has no header row" }
        val headers = rows.first().map { it.trim().lowercase() }
        fun column(vararg names: String): Int? {
            for (name in names) {
                val index = headers.indexOf(name)
                if (index >= 0) return index
            }
            return null
        }

        val named = column("title", "track name", "name")
        // Exportify translates its headers into the browser's language ("Track-Name", "Nombre de la canción") but keeps
        // the column order, so a file whose first column holds Spotify track links is read by position.
        val exportify = named == null && headers.size >= EXPORTIFY_COLUMNS &&
            rows.drop(1).firstOrNull()?.firstOrNull()?.trim()?.startsWith("spotify:track:") == true
        val title = named ?: if (exportify) 1 else throw IllegalArgumentException("CSV has no title column")
        val artist = if (exportify) 3 else column("artist", "artist name(s)", "artists")
        val album = if (exportify) 5 else column("album", "album name")
        val duration = if (exportify) 12 else column("duration", "duration (ms)", "track duration (ms)")
        val isrc = if (exportify) 16 else column("isrc")
        val uri = if (exportify) 0 else column("track uri", "spotify uri", "uri")

        fun rowValue(row: List<String>, column: Int?) = column?.let { row.getOrNull(it)?.trim() }.orEmpty()
        val tracks = rows.drop(1).mapNotNull { row ->
            val name = rowValue(row, title)
            if (name.isEmpty()) return@mapNotNull null
            val artists = rowValue(row, artist).split(';').map { it.trim() }.filter { it.isNotEmpty() }
            RemoteTrack(
                title = name,
                artists = artists,
                album = rowValue(row, album).ifEmpty { null },
                durationMs = parseCsvDuration(rowValue(row, duration)),
                isrc = rowValue(row, isrc).ifEmpty { null },
                remoteId = rowValue(row, uri).ifEmpty { null },
            )
        }
        return listOf(ParsedPlaylist(file.nameWithoutExtension, tracks))
    }
}

/** Track URI, Track Name, Artist URI(s), Artist Name(s), Album URI, Album Name, … Track Duration (ms) is 12, ISRC 16. */
private const val EXPORTIFY_COLUMNS = 17

private fun parseCsvDuration(raw: String): Long? {
    if (raw.isEmpty()) return null
    if (':' !in raw) return raw.toLongOrNull()
    val parts = raw.split(':').map { it.toLongOrNull() ?: return null }
    if (parts.size !in 2..3 || parts.any { it < 0 }) return null
    return parts.reduce { total, part -> total * 60 + part } * 1000
}

private fun csvRows(text: String): List<List<String>> {
    val input = text.removePrefix("\uFEFF")
    if (input.isEmpty()) return emptyList()
    val rows = mutableListOf<List<String>>()
    val row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0

    fun finishRow() {
        row += field.toString()
        field.clear()
        if (row.any { it.isNotBlank() }) rows += row.toList()
        row.clear()
    }

    while (i < input.length) {
        when (val c = input[i]) {
            '"' -> if (quoted && i + 1 < input.length && input[i + 1] == '"') {
                field.append('"')
                i++
            } else {
                quoted = !quoted
            }
            ',' -> if (quoted) field.append(c) else {
                row += field.toString()
                field.clear()
            }
            '\r', '\n' -> if (quoted) {
                field.append(c)
            } else {
                finishRow()
                if (c == '\r' && i + 1 < input.length && input[i + 1] == '\n') i++
            }
            else -> field.append(c)
        }
        i++
    }
    require(!quoted) { "CSV has an unclosed quoted field" }
    if (field.isNotEmpty() || row.isNotEmpty()) finishRow()
    return rows
}
