package `in`.schlk.ahoy

import android.content.Context
import `in`.schlk.ahoy.importer.free.FreeFile
import `in`.schlk.ahoy.importer.free.FreeTrack
import `in`.schlk.ahoy.importer.free.SourceId
import `in`.schlk.ahoy.library.DownloadJob
import `in`.schlk.ahoy.library.Library
import java.util.UUID

internal suspend fun queueFreeDownload(context: Context, library: Library, track: FreeTrack, file: FreeFile, entryId: String? = null): DownloadJob {
    val allowedHosts = when (track.source) {
        SourceId.INTERNET_ARCHIVE -> "archive.org .archive.org"
        SourceId.JAMENDO -> ".jamendo.com"
    }
    val job = DownloadJob(
        id = UUID.randomUUID().toString(),
        source = track.source.name.lowercase(),
        url = file.url,
        allowedHosts = allowedHosts,
        checksumAlgorithm = file.sha1?.let { "SHA-1" },
        checksumHex = file.sha1,
        format = file.format.extension,
        title = file.title ?: track.title,
        artist = track.artist,
        album = track.album ?: track.title,
        durationMs = file.durationMs,
        pageUrl = track.pageUrl,
        licenceUrl = track.licenceUrl,
        credit = listOfNotNull(track.artist.ifEmpty { null }, track.termsNote).joinToString(" · "),
        entryId = entryId,
        createdAt = System.currentTimeMillis(),
    )
    library.upsert(job)
    DownloadWorker.enqueue(context)
    return job
}
