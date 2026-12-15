package `in`.schlk.ahoy

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.ScanWorker

enum class Screen { SONGS, SETTINGS, TRASH }

class MainActivity : ComponentActivity() {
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
                BackHandler(enabled = screen != Screen.SONGS) {
                    screen = if (screen == Screen.TRASH) Screen.SETTINGS else Screen.SONGS
                }
                when (screen) {
                    Screen.SONGS -> SongsScreen(library, openSettings = { screen = Screen.SETTINGS })
                    Screen.SETTINGS -> SettingsScreen(library, back = { screen = Screen.SONGS }, openTrash = { screen = Screen.TRASH })
                    Screen.TRASH -> TrashScreen(library, back = { screen = Screen.SETTINGS })
                }
            }
        }
    }
}
