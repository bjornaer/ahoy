package `in`.schlk.ahoy

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Decoded covers by path, size and file version; ~16 MB covers a screen of thumbnails plus the big player cover. */
private val covers = object : LruCache<String, ImageBitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

/** Decodes [file] off the main thread, downsampled so its longer side is about [maxPx]; null if missing or unreadable. */
internal suspend fun loadCover(file: File, maxPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    if (!file.isFile) return@withContext null
    val key = "${file.path}@${file.lastModified()}/$maxPx"
    covers.get(key)?.let { return@withContext it }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        ?.asImageBitmap()?.also { covers.put(key, it) }
}

/** A cover from disk, or a plain tile while it loads or when there is none. The caller's [modifier] sets size and shape. */
@Composable
internal fun CoverImage(file: File?, maxPx: Int, modifier: Modifier) {
    val bitmap by produceState<ImageBitmap?>(null, file?.path, file?.lastModified(), maxPx) {
        value = file?.let { loadCover(it, maxPx) }
    }
    bitmap?.let { Image(it, null, modifier, contentScale = ContentScale.Crop) }
        ?: Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
}

/** A song's cover file, which may not exist. Unlike [artFile] it doesn't create the folder, so rows can call it freely. */
internal fun coverFile(context: Context, songId: String) = File(context.filesDir, "art/$songId")

/**
 * A playlist's picture: the covers of its first four songs that have one, as a 2×2 grid; a single cover
 * when it has fewer than four; a plain tile when none. [entryCount] reloads it when songs are added or removed.
 */
@Composable
internal fun PlaylistMosaic(library: Library, playlistId: String, entryCount: Int, modifier: Modifier) {
    val context = LocalContext.current
    val files by produceState(emptyList<File>(), playlistId, entryCount) {
        value = withContext(Dispatchers.IO) {
            library.entriesNow(playlistId).mapNotNull { it.songId }.distinct().asSequence()
                .map { coverFile(context, it) }.filter { it.isFile }.take(4).toList()
        }
    }
    if (files.size < 4) {
        CoverImage(files.firstOrNull(), maxPx = 160, modifier = modifier)
    } else {
        Column(modifier) {
            files.chunked(2).forEach { row ->
                Row(Modifier.weight(1f)) {
                    row.forEach { CoverImage(it, maxPx = 80, modifier = Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
    }
}
