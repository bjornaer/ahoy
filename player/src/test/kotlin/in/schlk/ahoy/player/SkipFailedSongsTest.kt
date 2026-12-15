package `in`.schlk.ahoy.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkipFailedSongsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var player: ExoPlayer

    @Before fun setUp() {
        player = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext()).build()
        player.addListener(SkipFailedSongs(player))
    }

    @After fun tearDown() = player.release()

    private fun missing(n: Int) = MediaItem.fromUri(Uri.fromFile(File(tmp.root, "gone$n.wav")))

    /** One second of 16-bit mono silence. */
    private fun good(): MediaItem {
        val pcm = 44_100 * 2
        val wav = ByteBuffer.allocate(44 + pcm).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcm); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(44_100); putInt(44_100 * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(pcm)
        }.array()
        return MediaItem.fromUri(Uri.fromFile(tmp.newFile("ok.wav").apply { writeBytes(wav) }))
    }

    private fun start(items: List<MediaItem>) {
        player.setMediaItems(items)
        player.prepare()
        player.play()
    }

    @Test fun twoFailuresThenAGoodSongPlaysIt() {
        start(listOf(missing(1), missing(2), good()))
        runMainLooperUntil { player.playbackState == Player.STATE_READY }
        assertEquals(2, player.currentMediaItemIndex)
    }

    @Test fun threeFailuresInARowStop() {
        start(listOf(missing(1), missing(2), missing(3), good()))
        runMainLooperUntil { player.playerError != null && player.currentMediaItemIndex == 2 }
        repeat(50) { org.robolectric.shadows.ShadowLooper.idleMainLooper() }
        assertEquals(2, player.currentMediaItemIndex)
        assertNotNull(player.playerError)
    }

    @Test fun failureOnLastSongStops() {
        start(listOf(missing(1)))
        runMainLooperUntil { player.playerError != null }
        assertEquals(0, player.currentMediaItemIndex)
    }
}
