package `in`.schlk.ahoy.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

/** Spec: a song that fails to open is skipped; after [limit] failures in a row, playback stops. */
class SkipFailedSongs(private val player: Player, private val limit: Int = 3) : Player.Listener {
    private var failuresInARow = 0

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_READY) failuresInARow = 0
    }

    override fun onPlayerError(error: PlaybackException) {
        failuresInARow++
        // Stopping = staying in the error state; play() from a controller prepares again.
        if (failuresInARow >= limit || !player.hasNextMediaItem()) {
            failuresInARow = 0
            return
        }
        player.seekToNextMediaItem()
        player.prepare()
    }
}
