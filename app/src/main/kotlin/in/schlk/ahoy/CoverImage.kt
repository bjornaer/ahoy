package `in`.schlk.ahoy

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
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

/**
 * A cover from disk, or while it loads or when there is none a tile with [label]'s first letter (the artist, say),
 * tinted by the label so rows without art still differ at a glance. The caller's [modifier] sets size and shape.
 */
@Composable
internal fun CoverImage(file: File?, maxPx: Int, modifier: Modifier, label: String? = null) {
    val bitmap by produceState<ImageBitmap?>(null, file?.path, file?.lastModified(), maxPx) {
        value = file?.let { loadCover(it, maxPx) }
    }
    bitmap?.let { Image(it, null, modifier, contentScale = ContentScale.Crop) } ?: CoverPlaceholder(label, modifier)
}

@Composable
private fun CoverPlaceholder(label: String?, modifier: Modifier) {
    val surface = MaterialTheme.colorScheme.surfaceVariant
    // Letters only: "2021-01-03_2_The_First_Nowell" gets a T, not a 2.
    val initial = label?.firstOrNull { it.isLetter() }?.uppercaseChar()
    if (label == null || initial == null) {
        Box(modifier.background(surface))
        return
    }
    // Themes often use one colour for all their accents, so the hue comes from the label itself:
    // soft and muted, light on light themes and dark on dark ones.
    val dark = surface.luminance() < 0.5f
    val hue = Math.floorMod(label.lowercase().hashCode(), 360).toFloat()
    val background = Color.hsl(hue, 0.30f, if (dark) 0.28f else 0.82f)
    val letter = Color.hsl(hue, 0.35f, if (dark) 0.85f else 0.30f)
    BoxWithConstraints(modifier.background(background), contentAlignment = Alignment.Center) {
        val size = with(LocalDensity.current) { (minOf(maxWidth, maxHeight) * 0.45f).toSp() }
        Text(initial.toString(), color = letter, fontSize = size, fontWeight = FontWeight.Medium)
    }
}

/** A song's cover file, which may not exist. Unlike [artFile] it doesn't create the folder, so rows can call it freely. */
internal fun coverFile(context: Context, songId: String) = File(context.filesDir, "art/$songId")

/**
 * A playlist's picture: the covers of its first four songs that have one, as a 2×2 grid; a single cover
 * when it has fewer than four; a plain tile when none. [entryCount] reloads it when songs are added or removed.
 */
@Composable
internal fun PlaylistMosaic(library: Library, playlistId: String, entryCount: Int, modifier: Modifier, name: String? = null) {
    val context = LocalContext.current
    val files by produceState(emptyList<File>(), playlistId, entryCount) {
        value = withContext(Dispatchers.IO) {
            library.entriesNow(playlistId).mapNotNull { it.songId }.distinct().asSequence()
                .map { coverFile(context, it) }.filter { it.isFile }.take(4).toList()
        }
    }
    if (files.size < 4) {
        CoverImage(files.firstOrNull(), maxPx = 160, modifier = modifier, label = name)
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
