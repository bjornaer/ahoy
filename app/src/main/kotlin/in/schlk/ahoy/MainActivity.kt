package `in`.schlk.ahoy

import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.ScanWorker
import `in`.schlk.ahoy.player.PlaybackService

enum class Screen { SONGS, SETTINGS, TRASH, PLAYLISTS, PLAYLIST, NOW_PLAYING }

class MainActivity : ComponentActivity() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller by mutableStateOf<MediaController?>(null)

    // The service skips the song; this only tells the user which one.
    private val errorToast = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val title = controller?.mediaMetadata?.title ?: return
            Toast.makeText(this@MainActivity, getString(R.string.could_not_play, title), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // also picks status bar icon colour for light/dark
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) ScanWorker.enqueue(this) // spec: scan when the app opens
        val library = Library.get(this)
        setContent {
            val dark = isSystemInDarkTheme()
            val context = LocalContext.current
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                var screen by rememberSaveable { mutableStateOf(Screen.SONGS) }
                var playlistId by rememberSaveable { mutableStateOf<String?>(null) }
                var beforeNowPlaying by rememberSaveable { mutableStateOf(Screen.SONGS) }
                BackHandler(enabled = screen != Screen.SONGS) {
                    screen = when (screen) {
                        Screen.TRASH -> Screen.SETTINGS
                        Screen.PLAYLIST -> Screen.PLAYLISTS
                        Screen.NOW_PLAYING -> beforeNowPlaying
                        else -> Screen.SONGS
                    }
                }
                val player = controller
                if (screen == Screen.NOW_PLAYING && player != null) {
                    NowPlayingScreen(player, back = { screen = beforeNowPlaying })
                    return@MaterialTheme
                }
                val play: (List<String>, Int) -> Unit = { ids, index -> player?.let { playSongs(it, ids, index) } }
                Surface {
                    Column(Modifier.fillMaxSize()) {
                        // Screens draw their own Scaffold; the navigation bar below takes the system nav inset.
                        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.navigationBars)) {
                            when (screen) {
                                Screen.SETTINGS -> SettingsScreen(library, back = { screen = Screen.SONGS }, openTrash = { screen = Screen.TRASH })
                                Screen.TRASH -> TrashScreen(library, back = { screen = Screen.SETTINGS })
                                Screen.PLAYLISTS -> PlaylistsScreen(library, open = { playlistId = it; screen = Screen.PLAYLIST })
                                Screen.PLAYLIST -> PlaylistScreen(library, playlistId.orEmpty(), play, back = { screen = Screen.PLAYLISTS })
                                else -> SongsScreen(library, play, openSettings = { screen = Screen.SETTINGS })
                            }
                        }
                        if (player != null && rememberPlayerSnapshot(player).hasQueue) {
                            MiniPlayer(player, open = { beforeNowPlaying = screen; screen = Screen.NOW_PLAYING })
                        }
                        NavigationBar {
                            NavigationBarItem(
                                selected = screen in setOf(Screen.SONGS, Screen.SETTINGS, Screen.TRASH),
                                onClick = { screen = Screen.SONGS },
                                icon = { Icon(Icons.Default.Home, null) },
                                label = { Text(stringResource(R.string.songs)) },
                            )
                            NavigationBarItem(
                                selected = screen in setOf(Screen.PLAYLISTS, Screen.PLAYLIST),
                                onClick = { screen = Screen.PLAYLISTS },
                                icon = { Icon(Icons.AutoMirrored.Filled.List, null) },
                                label = { Text(stringResource(R.string.playlists)) },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        controllerFuture = future
        future.addListener({
            controller = future.get().also { it.addListener(errorToast) }
        }, mainExecutor)
    }

    override fun onStop() {
        controllerFuture?.let(MediaController::releaseFuture)
        controllerFuture = null
        controller = null
        super.onStop()
    }
}
