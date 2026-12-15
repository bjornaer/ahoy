package `in`.schlk.ahoy.library

import android.content.Context
import java.io.File

/** The folder Ahoy owns. Behind an interface because getExternalMediaDirs is deprecated (spec). */
interface LibraryRoot {
    val dir: File
    val songs get() = File(dir, "Songs")
    val playlists get() = File(dir, "Playlists")
    val incoming get() = File(dir, ".incoming")
    val trash get() = File(dir, ".trash")

    /** Returns the folders it had to create. */
    fun ensureDirs(): List<File> = listOf(songs, playlists, incoming, trash).filter { !it.isDirectory && it.mkdirs() }
}

@Suppress("DEPRECATION")
class MediaDirsRoot(context: Context) : LibraryRoot {
    override val dir: File = context.externalMediaDirs[0]
}
