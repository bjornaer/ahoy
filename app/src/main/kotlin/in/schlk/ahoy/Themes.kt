package `in`.schlk.ahoy

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

/**
 * A named theme. Adding a theme = adding one entry to [THEMES]; nothing else.
 * Names are proper nouns and stay the same in every language.
 */
data class AhoyTheme(
    val id: String,
    val name: String,
    val dark: Boolean,
    val gradientStart: Color,
    val gradientEnd: Color,
    val surface: Color,
    val accent: Color,
    val text: Color,
)

val THEMES = listOf(
    AhoyTheme("synthwave", "Synthwave", true, Color(0xFF2B0B4E), Color(0xFF7A1F6B), Color(0xFF1E0A38), Color(0xFFFF6EC7), Color(0xFFFFFFFF)),
    AhoyTheme("dub", "Dub", true, Color(0xFF0B2E1F), Color(0xFF5C4A0A), Color(0xFF0A2418), Color(0xFFF2C230), Color(0xFFFFF8E1)),
    AhoyTheme("tango", "Tango", true, Color(0xFF2A0508), Color(0xFF7A1020), Color(0xFF240608), Color(0xFFE8B04A), Color(0xFFFFF1E6)),
    AhoyTheme("jazz", "Jazz", true, Color(0xFF061A33), Color(0xFF1D4E79), Color(0xFF08182B), Color(0xFF6EC1FF), Color(0xFFF2F8FF)),
    AhoyTheme("acid_house", "Acid House", true, Color(0xFF0D0D0D), Color(0xFF2F4000), Color(0xFF141414), Color(0xFFD7FF1E), Color(0xFFFFFFFF)),
    AhoyTheme("black_metal", "Black Metal", true, Color(0xFF000000), Color(0xFF1C1C1C), Color(0xFF000000), Color(0xFFE0E0E0), Color(0xFFFFFFFF)),
    AhoyTheme("bossa_nova", "Bossa Nova", false, Color(0xFFFFE9C7), Color(0xFF9EDCCB), Color(0xFFFFF8EC), Color(0xFF0B5F53), Color(0xFF1C2B28)),
    AhoyTheme("shoegaze", "Shoegaze", false, Color(0xFFE9D5F5), Color(0xFFF7C6D4), Color(0xFFFBF4FC), Color(0xFF7A2E7A), Color(0xFF2A1A33)),
)

const val SYSTEM_THEME = "system"

/** Material 3 roles from the five theme colours. Text on accent uses the surface colour. */
fun AhoyTheme.colorScheme(): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    fun mix(amount: Float) = lerp(surface, text, amount) // surface nudged towards text, for depth and outlines
    return base.copy(
        primary = accent, onPrimary = surface,
        primaryContainer = accent, onPrimaryContainer = surface,
        inversePrimary = surface, // snackbar action sits on inverseSurface (= text)
        secondary = accent, onSecondary = surface,
        secondaryContainer = accent, onSecondaryContainer = surface, // selected nav item, current queue row
        tertiary = accent, onTertiary = surface,
        tertiaryContainer = accent, onTertiaryContainer = surface,
        background = gradientStart, onBackground = text,
        surface = surface, onSurface = text,
        surfaceVariant = mix(0.10f), onSurfaceVariant = onSurfaceVariant(),
        surfaceTint = surface, // no accent wash on elevated surfaces
        inverseSurface = text, inverseOnSurface = surface,
        outline = mix(0.55f), outlineVariant = mix(0.25f),
        surfaceBright = mix(0.08f), surfaceDim = surface,
        surfaceContainerLowest = surface, surfaceContainerLow = mix(0.02f),
        surfaceContainer = mix(0.04f), surfaceContainerHigh = mix(0.06f), surfaceContainerHighest = mix(0.08f),
    )
}

/** Secondary text (artist, durations): a touch dimmer than [AhoyTheme.text], still readable on every background. */
fun AhoyTheme.onSurfaceVariant(): Color = lerp(text, surface, 0.18f)

/** What the screens draw with: a colour scheme plus the background gradient. */
class Look(val scheme: ColorScheme, val top: Color, val bottom: Color, val dark: Boolean)

val LocalGradient = staticCompositionLocalOf { Brush.verticalGradient(listOf(Color.Black, Color.Black)) }

/** Lists and top bars sit on the gradient, so they stay transparent. */
@Composable fun rowColors() = ListItemDefaults.colors(containerColor = Color.Transparent)

/** Outlined buttons on the gradient: the spec keeps accent off small text there. Dialog buttons keep the accent. */
@Composable fun onGradientButtonColors() = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground)

@Composable fun barColors() = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)

private fun systemLook(context: Context, dark: Boolean): Look {
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    return Look(scheme, scheme.background, scheme.background, dark)
}

fun lookFor(themeId: String, context: Context, systemDark: Boolean): Look =
    THEMES.firstOrNull { it.id == themeId }?.let { Look(it.colorScheme(), it.gradientStart, it.gradientEnd, it.dark) }
        ?: systemLook(context, systemDark)

private fun ColorScheme.blend(to: ColorScheme, t: Float): ColorScheme {
    fun m(a: Color, b: Color) = lerp(a, b, t)
    return to.copy(
        primary = m(primary, to.primary), onPrimary = m(onPrimary, to.onPrimary),
        primaryContainer = m(primaryContainer, to.primaryContainer), onPrimaryContainer = m(onPrimaryContainer, to.onPrimaryContainer),
        inversePrimary = m(inversePrimary, to.inversePrimary),
        secondary = m(secondary, to.secondary), onSecondary = m(onSecondary, to.onSecondary),
        secondaryContainer = m(secondaryContainer, to.secondaryContainer), onSecondaryContainer = m(onSecondaryContainer, to.onSecondaryContainer),
        tertiary = m(tertiary, to.tertiary), onTertiary = m(onTertiary, to.onTertiary),
        tertiaryContainer = m(tertiaryContainer, to.tertiaryContainer), onTertiaryContainer = m(onTertiaryContainer, to.onTertiaryContainer),
        background = m(background, to.background), onBackground = m(onBackground, to.onBackground),
        surface = m(surface, to.surface), onSurface = m(onSurface, to.onSurface),
        surfaceVariant = m(surfaceVariant, to.surfaceVariant), onSurfaceVariant = m(onSurfaceVariant, to.onSurfaceVariant),
        surfaceTint = m(surfaceTint, to.surfaceTint),
        inverseSurface = m(inverseSurface, to.inverseSurface), inverseOnSurface = m(inverseOnSurface, to.inverseOnSurface),
        outline = m(outline, to.outline), outlineVariant = m(outlineVariant, to.outlineVariant),
        surfaceBright = m(surfaceBright, to.surfaceBright), surfaceDim = m(surfaceDim, to.surfaceDim),
        surfaceContainerLowest = m(surfaceContainerLowest, to.surfaceContainerLowest),
        surfaceContainerLow = m(surfaceContainerLow, to.surfaceContainerLow),
        surfaceContainer = m(surfaceContainer, to.surfaceContainer),
        surfaceContainerHigh = m(surfaceContainerHigh, to.surfaceContainerHigh),
        surfaceContainerHighest = m(surfaceContainerHighest, to.surfaceContainerHighest),
    )
}

private class Holder(var look: Look?)

/**
 * Applies [themeId] with a 300 ms colour fade (none when system animations are off).
 * Switching mid-fade starts from the half-blended colours, so nothing jumps.
 */
@Composable
fun AhoyThemed(themeId: String, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val target = remember(themeId, systemDark) { lookFor(themeId, context, systemDark) }
    val last = remember { Holder(null) }
    val from = remember(target) { last.look ?: target }
    val progress = remember(target) { Animatable(if (from === target || animationsOff(context)) 1f else 0f) }
    LaunchedEffect(target) { progress.animateTo(1f, tween(300)) }
    val t = progress.value
    val shown = if (t >= 1f) target else Look(from.scheme.blend(target.scheme, t), lerp(from.top, target.top, t), lerp(from.bottom, target.bottom, t), target.dark)
    SideEffect { last.look = shown }

    val activity = LocalActivity.current as? ComponentActivity
    LaunchedEffect(target.dark) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (target.dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        activity?.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    MaterialTheme(colorScheme = shown.scheme) {
        CompositionLocalProvider(LocalGradient provides Brush.verticalGradient(listOf(shown.top, shown.bottom)), content = content)
    }
}

private fun animationsOff(context: Context) =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** The app's settings file; read before the first frame so the right theme shows from the start. */
object ThemeSetting {
    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun load(context: Context): String = prefs(context).getString("theme", SYSTEM_THEME) ?: SYSTEM_THEME
    fun save(context: Context, id: String) = prefs(context).edit { putString("theme", id) }
}

/** Used by the picker preview for the System card. */
@Composable
fun systemPreview(): Look = lookFor(SYSTEM_THEME, LocalContext.current, isSystemInDarkTheme())

