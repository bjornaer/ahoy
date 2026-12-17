package `in`.schlk.ahoy

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.background
import androidx.activity.SystemBarStyle
import android.content.res.Configuration
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import `in`.schlk.ahoy.importer.free.InternetArchiveSource
import `in`.schlk.ahoy.importer.free.JamendoSource
import `in`.schlk.ahoy.importer.streaming.SecretStore
import `in`.schlk.ahoy.importer.streaming.SpotifyPlaylistProvider
import `in`.schlk.ahoy.importer.streaming.YouTubePlaylistProvider
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.ScanWorker
import `in`.schlk.ahoy.player.PlaybackService
import java.io.File

enum class Screen { SONGS, SETTINGS, TRASH, CREDITS, PLAYLISTS, PLAYLIST, NOW_PLAYING, IMPORT, STREAM_IMPORT, FREE_MUSIC, DUPLICATES, DOWNLOADS }

class MainActivity : ComponentActivity() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller by mutableStateOf<MediaController?>(null)
    private var sharedAudio by mutableStateOf<List<Uri>>(emptyList())
    private var sharedLink by mutableStateOf<SharedLink?>(null)
    // Set by a tap on the download notification; the UI moves to the Downloads tab and clears it.
    private var openDownloads by mutableStateOf(false)

    // The service skips the song; this only tells the user which one.
    private val errorToast = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val title = controller?.mediaMetadata?.title ?: return
            Toast.makeText(this@MainActivity, getString(R.string.could_not_play, title), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val savedTheme = ThemeSetting.load(this)
        // Bars match the theme from the first frame; AhoyThemed keeps them in step after that.
        val dark = THEMES.firstOrNull { it.id == savedTheme }?.dark
            ?: ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
        val transparent = android.graphics.Color.TRANSPARENT
        val barStyle = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            ScanWorker.enqueue(this) // spec: scan when the app opens
            DownloadWorker.enqueue(this) // picks up jobs left queued when the process was killed
            openDownloads = intent.action == ACTION_OPEN_DOWNLOADS
        }
        val library = Library.get(this)
        val youtubeProvider = YouTubePlaylistProvider(this)
        val spotifyProvider = SpotifyPlaylistProvider()
        val jamendoSecrets = SecretStore(this, "jamendo_credentials")
        val freeSources = listOf(
            InternetArchiveSource(),
            JamendoSource(clientId = { jamendoSecrets.get("client_id") }, cacheDir = File(cacheDir, "jamendo")),
        )
        consumeAudioIntent(intent)
        setContent {
            var themeId by rememberSaveable { mutableStateOf(savedTheme) }
            AhoyThemed(themeId) {
                LaunchedEffect(Unit) { AppUpdate.check(this@MainActivity) }
                val shared = sharedAudio
                LaunchedEffect(shared) {
                    if (shared.isNotEmpty()) {
                        val result = ingestAudioUris(this@MainActivity, library, shared)
                        Toast.makeText(this@MainActivity, getString(R.string.shared_import_result, result.added, result.failed), Toast.LENGTH_SHORT).show()
                        sharedAudio = emptyList()
                    }
                }
                Box(Modifier.fillMaxSize().background(LocalGradient.current)) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                        var screen by rememberSaveable { mutableStateOf(Screen.SONGS) }
                        var playlistId by rememberSaveable { mutableStateOf<String?>(null) }
                        var beforeNowPlaying by rememberSaveable { mutableStateOf(Screen.SONGS) }
                        var importService by rememberSaveable { mutableStateOf(ImportService.FILE) }
                        var importReturn by rememberSaveable { mutableStateOf(Screen.SONGS) }
                        var freeQuery by rememberSaveable { mutableStateOf("") }
                        var freeEntryId by rememberSaveable { mutableStateOf<String?>(null) }
                        val activeDownloads by library.activeDownloadCount.collectAsStateWithLifecycle(0)
                        LaunchedEffect(sharedLink) {
                            sharedLink?.let { importService = it.service; screen = Screen.STREAM_IMPORT }
                        }
                        LaunchedEffect(openDownloads) {
                            if (openDownloads) {
                                screen = Screen.DOWNLOADS
                                openDownloads = false
                            }
                        }
                        BackHandler(enabled = screen != Screen.SONGS) {
                            screen = when (screen) {
                                Screen.TRASH, Screen.CREDITS -> Screen.SETTINGS
                                Screen.PLAYLIST -> Screen.PLAYLISTS
                                Screen.NOW_PLAYING -> beforeNowPlaying
                                Screen.FREE_MUSIC -> if (freeEntryId != null) Screen.PLAYLIST else Screen.SONGS
                                else -> Screen.SONGS
                            }
                        }
                        val player = controller
                        if (screen == Screen.NOW_PLAYING && player != null) {
                            NowPlayingScreen(player, back = { screen = beforeNowPlaying })
                            return@CompositionLocalProvider
                        }
                        val play: (List<String>, Int) -> Unit = { ids, index -> player?.let { playSongs(it, ids, index) } }
                        run {
                            Column(Modifier.fillMaxSize()) {
                                // Screens draw their own Scaffold; the navigation bar below takes the system nav inset.
                                Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.navigationBars)) {
                                    when (screen) {
                                        Screen.SETTINGS -> SettingsScreen(library, themeId, onTheme = { themeId = it; ThemeSetting.save(this@MainActivity, it) }, back = { screen = Screen.SONGS }, openTrash = { screen = Screen.TRASH }, openCredits = { screen = Screen.CREDITS })
                                        Screen.IMPORT -> ImportScreen(
                                            library,
                                            back = { screen = importReturn },
                                            done = { screen = if (importReturn == Screen.PLAYLIST) Screen.PLAYLIST else Screen.DUPLICATES },
                                        )
                                        Screen.STREAM_IMPORT -> StreamingImportScreen(
                                            importService,
                                            library,
                                            back = { screen = Screen.SONGS },
                                            openPlaylist = { playlistId = it; screen = Screen.PLAYLIST },
                                            sharedLink = sharedLink?.takeIf { it.service == importService }?.url,
                                            onSharedLinkUsed = { sharedLink = null },
                                            urlProvider = when (importService) {
                                                ImportService.SPOTIFY -> spotifyProvider
                                                ImportService.YOUTUBE -> youtubeProvider
                                                else -> null
                                            },
                                        )
                                        Screen.FREE_MUSIC -> FreeMusicScreen(
                                            library,
                                            freeSources,
                                            freeQuery,
                                            freeEntryId,
                                            back = { screen = if (freeEntryId != null) Screen.PLAYLIST else Screen.SONGS },
                                            openPlaylist = { playlistId = it; screen = Screen.PLAYLIST },
                                        )
                                        Screen.DOWNLOADS -> DownloadsScreen(library)
                                        Screen.DUPLICATES -> DuplicatesScreen(library, play, back = { screen = Screen.SONGS })
                                        Screen.TRASH -> TrashScreen(library, back = { screen = Screen.SETTINGS })
                                        Screen.CREDITS -> CreditsScreen(library, back = { screen = Screen.SETTINGS })
                                        Screen.PLAYLISTS -> PlaylistsScreen(library, open = { playlistId = it; screen = Screen.PLAYLIST })
                                        Screen.PLAYLIST -> PlaylistScreen(
                                            library,
                                            playlistId.orEmpty(),
                                            play,
                                            back = { screen = Screen.PLAYLISTS },
                                            addFromComputer = { importReturn = Screen.PLAYLIST; screen = Screen.IMPORT },
                                            searchFreeMusic = { entryId, query ->
                                                freeEntryId = entryId
                                                freeQuery = query
                                                screen = Screen.FREE_MUSIC
                                            },
                                        )
                                        else -> SongsScreen(
                                            library,
                                            play,
                                            openSettings = { screen = Screen.SETTINGS },
                                            openImport = { importReturn = Screen.SONGS; screen = Screen.IMPORT },
                                            openStreaming = { importService = it; screen = Screen.STREAM_IMPORT },
                                            openFreeMusic = { freeEntryId = null; freeQuery = ""; screen = Screen.FREE_MUSIC },
                                            openDuplicates = { screen = Screen.DUPLICATES },
                                            openPlaylist = { playlistId = it; screen = Screen.PLAYLIST },
                                        )
                                    }
                                }
                                if (player != null && rememberPlayerSnapshot(player).hasQueue) {
                                    MiniPlayer(player, open = { beforeNowPlaying = screen; screen = Screen.NOW_PLAYING })
                                }
                                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                                    NavigationBarItem(
                                        selected = screen in setOf(Screen.SONGS, Screen.SETTINGS, Screen.TRASH, Screen.CREDITS, Screen.IMPORT, Screen.STREAM_IMPORT, Screen.FREE_MUSIC, Screen.DUPLICATES),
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
                                    NavigationBarItem(
                                        selected = screen == Screen.DOWNLOADS,
                                        onClick = { screen = Screen.DOWNLOADS },
                                        icon = {
                                            BadgedBox(badge = { if (activeDownloads > 0) Badge { Text("$activeDownloads") } }) {
                                                Icon(painterResource(R.drawable.ic_download), null)
                                            }
                                        },
                                        label = { Text(stringResource(R.string.downloads)) },
                                    )
                                }
                            }
                    }
                }
            }
        }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeAudioIntent(intent)
        if (intent.action == ACTION_OPEN_DOWNLOADS) openDownloads = true
    }

    @Suppress("DEPRECATION")
    private fun consumeAudioIntent(intent: Intent) {
        val streams = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let(streams::add)
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let(streams::addAll)
        }
        intent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(streams::add)
        }
        if (streams.isEmpty()) {
            if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                sharedLink = sharedLinkFrom(text)
                if (sharedLink == null) Toast.makeText(this, R.string.shared_link_unsupported, Toast.LENGTH_LONG).show()
                intent.action = Intent.ACTION_MAIN
                intent.removeExtra(Intent.EXTRA_TEXT)
            }
            return
        }
        sharedAudio = streams.distinct()
        // Do not ingest the same grant again after rotation or process recreation.
        intent.action = Intent.ACTION_MAIN
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.clipData = null
    }

    override fun onStart() {
        super.onStart()
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        controllerFuture = future
        future.addListener({
            // onStop may already have released this future (start and stop in quick succession); get() would throw.
            if (controllerFuture !== future || future.isCancelled) return@addListener
            controller = runCatching { future.get() }.getOrNull()?.also { it.addListener(errorToast) }
        }, mainExecutor)
    }

    override fun onStop() {
        controllerFuture?.let(MediaController::releaseFuture)
        controllerFuture = null
        controller = null
        super.onStop()
    }

    companion object {
        const val ACTION_OPEN_DOWNLOADS = "in.schlk.ahoy.OPEN_DOWNLOADS"
    }
}

data class SharedLink(val service: ImportService, val url: String)

/** Apps share "Listen to X on Spotify: https://…" or a bare youtu.be link; only the URL and its service matter. */
internal fun sharedLinkFrom(text: String): SharedLink? {
    val url = Regex("""https?://\S+""").find(text)?.value ?: return null
    val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return null
    fun on(domain: String) = host == domain || host.endsWith(".$domain")
    return when {
        host == "open.spotify.com" -> SharedLink(ImportService.SPOTIFY, url)
        on("youtube.com") || on("youtu.be") -> SharedLink(ImportService.YOUTUBE, url)
        else -> null
    }
}
