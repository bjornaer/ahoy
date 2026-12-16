package `in`.schlk.ahoy.importer.free

enum class SourceId { INTERNET_ARCHIVE, JAMENDO }

enum class AudioFormat(val extension: String) {
    MP3("mp3"), OGG("ogg"), FLAC("flac"), M4A("m4a"), AAC("aac"), OPUS("opus"), WAV("wav"),
}

data class FreeFile(
    val url: String,
    val format: AudioFormat,
    val sizeBytes: Long?,
    val sha1: String?,
    val title: String? = null,
    val durationMs: Long? = null,
    val trackNumber: Int? = null,
)

data class FreeTrack(
    val remoteId: String,
    val source: SourceId,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long?,
    val pageUrl: String,
    val licenceUrl: String?,
    val termsNote: String?,
    val downloadable: Boolean,
    val files: List<FreeFile> = emptyList(),
    val previewUrl: String? = null,
)

interface FreeMusicSource {
    val id: SourceId
    suspend fun search(query: String, page: Int): List<FreeTrack>
    suspend fun files(track: FreeTrack): List<FreeFile>
}

data class CombinedSearch(val tracks: List<FreeTrack>, val errors: Map<SourceId, String>)
