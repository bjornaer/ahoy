package `in`.schlk.ahoy.library

import android.os.ParcelFileDescriptor
import com.kyant.taglib.TagLib
import java.io.File

data class Tags(val title: String?, val artist: String?, val album: String?, val isrc: String?, val durationMs: Long)

// Each TagLib call takes ownership of the fd it gets, hence dup().detachFd() per call (as in the probe).
fun readTags(file: File): Tags? = runCatching {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        val length = TagLib.getAudioProperties(fd.dup().detachFd())?.length?.toLong() ?: 0
        // WAV: TagLib returns no tags (step 1 finding), so the title falls back to the file name.
        val map = TagLib.getMetadata(fd.dup().detachFd(), readPictures = false)?.propertyMap
        fun tag(key: String) = map?.get(key)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        Tags(tag("TITLE"), tag("ARTIST"), tag("ALBUM"), tag("ISRC"), length)
    }
}.getOrNull()

/** WAV writes report success but change nothing (step 1), so they are skipped. */
fun writeTitle(file: File, title: String): Boolean = file.extension.lowercase() != "wav" && runCatching {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
        val map = TagLib.getMetadata(fd.dup().detachFd(), readPictures = false)?.propertyMap ?: return false
        map["TITLE"] = arrayOf(title)
        TagLib.savePropertyMap(fd.dup().detachFd(), map)
    }
}.getOrDefault(false)
