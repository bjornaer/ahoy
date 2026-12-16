package `in`.schlk.ahoy

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

/** Tag to name, each in its own language so it can be found whatever the app is showing. Empty tag: follow the phone. */
private val APP_LANGUAGES = listOf("en" to "English", "es" to "Español", "de" to "Deutsch", "pt-BR" to "Português (Brasil)")

/**
 * The globe in the Settings bar. Android 13+ keeps a per-app language itself (also under system settings > App
 * languages) and recreates the activity when it changes; notifications follow too.
 * ponytail: hidden below Android 13, where the app follows the phone's language; AppCompat could add it there.
 */
@Composable
internal fun LanguageButton() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val current = remember(open) { appLanguage(context) }
    Box {
        IconButton(onClick = { open = true }) { Icon(painterResource(R.drawable.ic_language), stringResource(R.string.language)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (listOf("" to stringResource(R.string.language_system)) + APP_LANGUAGES).forEach { (tag, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    trailingIcon = if (tag == current) ({ Icon(Icons.Default.Check, null) }) else null,
                    onClick = { open = false; setAppLanguage(context, tag) },
                )
            }
        }
    }
}

@RequiresApi(33)
private fun appLanguage(context: Context): String =
    context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()

@RequiresApi(33)
private fun setAppLanguage(context: Context, tag: String) {
    context.getSystemService(LocaleManager::class.java).applicationLocales =
        if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
}
