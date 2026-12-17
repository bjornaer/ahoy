// Media3 Compose widgets and ResolvingDataSource are marked unstable; pinned to 1.11.1, revisit on upgrade.
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package `in`.schlk.ahoy.player

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Song
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException

/**
 * Plays songs by id. Items carry "ahoy://song/<id>"; the file path is looked up when the
 * player opens it, so renaming or deleting a queued (or playing) song doesn't break the queue.
 */
class PlaybackService : MediaSessionService() {
    private val scope = MainScope()
    private lateinit var library: Library
    private lateinit var session: MediaSession
    private val saved: SharedPreferences by lazy { getSharedPreferences("queue", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        library = Library.get(this)
        val files = ResolvingDataSource.Factory(DefaultDataSource.Factory(this)) { spec ->
            val id = spec.uri.lastPathSegment
            if (spec.uri.scheme != SCHEME || id == null) spec
            // Runs on ExoPlayer's loader thread, never main; an unknown id fails like a missing file.
            else spec.withUri(Uri.fromFile(runBlocking { library.fileOf(id) } ?: throw FileNotFoundException("song $id")))
        }
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(files))
            // handleAudioFocus: pause for calls, duck for short sounds. Noisy: pause when headphones unplug.
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL) // keeps the CPU up with the screen off
            .build()
        player.addListener(SkipFailedSongs(player))
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                    )
                ) save()
            }
        })
        session = MediaSession.Builder(this, player).setCallback(Callback()).build()
        scope.launch { restore() }
        // Queue items copy title, artist and cover link when queued; this keeps them in step with later edits
        // (the details picker, a rename). Every write to the song table emits, and covers are written first.
        scope.launch { library.songs.collect(::refreshQueue) }
    }

    private fun refreshQueue(songs: List<Song>) {
        val player = session.player
        val byId = songs.associateBy { it.id }
        for (index in 0 until player.mediaItemCount) {
            val queued = player.getMediaItemAt(index)
            val song = byId[queued.mediaId] ?: continue // trashed songs keep their item; playback skips them
            val fresh = toMediaItem(applicationContext, song)
            val old = queued.mediaMetadata
            val new = fresh.mediaMetadata
            if (old.title != new.title || old.artist != new.artist || old.albumTitle != new.albumTitle || old.artworkUri != new.artworkUri) {
                // Same URI, so the playing song carries on uninterrupted.
                player.replaceMediaItem(index, fresh)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        save()
        val player = session.player
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf() // keep playing if it was
    }

    override fun onDestroy() {
        save()
        session.player.release()
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    private inner class Callback : MediaSession.Callback {
        // Controllers send ids only (Media3 strips URIs on the way in); rebuild full items here.
        override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>) =
            scope.future { library.songs(mediaItems.map { it.mediaId }).map { toMediaItem(applicationContext, it) } }

        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo) =
            scope.future { loadSaved() ?: error("nothing to resume") }
    }

    // ponytail: saved on item change/pause/mode change, not on a timer; a process kill mid-song loses
    // position within that song. Add a periodic save if that ever matters.
    private fun save() {
        val player = session.player
        saved.edit()
            .putString(KEY_IDS, (0 until player.mediaItemCount).joinToString(",") { player.getMediaItemAt(it).mediaId })
            .putInt(KEY_INDEX, player.currentMediaItemIndex)
            .putLong(KEY_POSITION, player.currentPosition)
            .putBoolean(KEY_SHUFFLE, player.shuffleModeEnabled)
            .putInt(KEY_REPEAT, player.repeatMode)
            .apply()
    }

    private suspend fun loadSaved(): MediaItemsWithStartPosition? {
        val ids = saved.getString(KEY_IDS, null)?.split(",")?.filter { it.isNotEmpty() }.orEmpty()
        val songs = library.songs(ids).ifEmpty { return null }
        val currentId = ids.getOrNull(saved.getInt(KEY_INDEX, 0))
        val index = songs.indexOfFirst { it.id == currentId }
        return if (index >= 0) MediaItemsWithStartPosition(songs.map { toMediaItem(applicationContext, it) }, index, saved.getLong(KEY_POSITION, 0))
        else MediaItemsWithStartPosition(songs.map { toMediaItem(applicationContext, it) }, 0, 0) // current song was purged: start over
    }

    private suspend fun restore() {
        val queue = loadSaved() ?: return
        val player = session.player
        if (player.mediaItemCount > 0) return // the user already started something while we loaded
        player.setMediaItems(queue.mediaItems, queue.startIndex, queue.startPositionMs)
        player.shuffleModeEnabled = saved.getBoolean(KEY_SHUFFLE, false)
        player.repeatMode = saved.getInt(KEY_REPEAT, Player.REPEAT_MODE_OFF)
        player.prepare()
    }

    private companion object {
        const val SCHEME = "ahoy"
        const val KEY_IDS = "ids"
        const val KEY_INDEX = "index"
        const val KEY_POSITION = "position"
        const val KEY_SHUFFLE = "shuffle"
        const val KEY_REPEAT = "repeat"

        fun artworkUri(context: Context, songId: String): Uri? = File(context.filesDir, "art/$songId").takeIf { it.isFile }
            ?.let { Uri.fromFile(it).buildUpon().appendQueryParameter("v", it.lastModified().toString()).build() }

        fun toMediaItem(context: Context, song: Song): MediaItem = MediaItem.Builder()
            .setMediaId(song.id)
            .setUri("$SCHEME://song/${song.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist.ifEmpty { null })
                    .setAlbumTitle(song.album.ifEmpty { null })
                    // A URI, not the bytes: a restored queue of thousands of songs would otherwise hold every
                    // cover in memory and copy them all to the UI. The version parameter makes a changed cover
                    // a new URI, so Media3's bitmap cache doesn't keep showing the old one; file reads ignore it.
                    .setArtworkUri(artworkUri(context, song.id))
                    .setDurationMs(song.durationMs.takeIf { it > 0 })
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build(),
            )
            .build()
    }
}
