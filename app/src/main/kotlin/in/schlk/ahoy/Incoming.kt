package `in`.schlk.ahoy

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class AudioIngestResult(val added: Int, val failed: Int)

internal suspend fun ingestAudioUris(context: Context, library: Library, uris: List<Uri>): AudioIngestResult {
    var added = 0
    var failed = 0
    for (uri in uris) {
        try {
            val file = copyUriToDirectory(context, uri, library.root.incoming, "shared-audio")
            library.ingest(file, null)
            added++
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed++
        }
    }
    return AudioIngestResult(added, failed)
}

/** Copy first with an already-safe name; Library.ingest performs the audio check afterwards. */
internal suspend fun copyUriToDirectory(context: Context, uri: Uri, directory: File, fallback: String): File = withContext(Dispatchers.IO) {
    directory.mkdirs()
    val rawName = displayName(context, uri) ?: uri.lastPathSegment
    var name = safeImportName(rawName, fallback)
    if (File(name).extension.isEmpty() && directory.name == ".incoming") {
        mimeExtension(context, uri)?.let { name += ".$it" }
    }
    val file = uniqueFile(directory, name)
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("Cannot open shared audio")
        file
    } catch (e: Exception) {
        file.delete()
        throw e
    }
}

internal fun safeImportName(raw: String?, fallback: String): String {
    val leaf = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\').trim()
    val clean = leaf.map { if (it in "/\\:*?\"<>|" || it < ' ') '_' else it }.joinToString("").trim()
    return if (clean.isEmpty() || clean == "." || clean == "..") fallback else clean
}

internal fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
}.getOrNull()

private fun mimeExtension(context: Context, uri: Uri): String? {
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(context.contentResolver.getType(uri))
        ?.lowercase()
        ?.let { if (it == "mpeg") "mp3" else it }
    return extension?.takeIf { it in Library.AUDIO_EXTENSIONS }
}

internal fun uniqueFile(directory: File, name: String): File {
    val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    val base = name.removeSuffix(extension)
    var candidate = File(directory, name)
    var number = 2
    while (candidate.exists()) candidate = File(directory, "$base ($number)$extension").also { number++ }
    return candidate
}
