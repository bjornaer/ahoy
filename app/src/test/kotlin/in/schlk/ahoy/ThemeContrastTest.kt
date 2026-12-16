package `in`.schlk.ahoy

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {
    /** WCAG 2 contrast ratio. */
    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun check(theme: AhoyTheme, what: String, fg: Color, bg: Color, min: Double = 4.5) {
        val ratio = contrast(fg, bg)
        assertTrue("${theme.name}: $what is %.2f:1, needs %.1f:1".format(ratio, min), ratio >= min)
    }

    @Test fun textIsReadableOnGradientEndsAndSurfaceInEveryTheme() {
        for (t in THEMES) {
            check(t, "text on gradient start", t.text, t.gradientStart)
            check(t, "text on gradient end", t.text, t.gradientEnd)
            check(t, "text on surface", t.text, t.surface)
            // Not in the brief, but the same promise for what the app also draws:
            check(t, "secondary text on gradient end", t.onSurfaceVariant(), t.gradientEnd)
            check(t, "secondary text on surface", t.onSurfaceVariant(), t.surface)
            check(t, "surface-coloured icon on accent", t.surface, t.accent)
        }
    }

    @Test fun themeIdsAreUnique() {
        assertTrue(THEMES.map { it.id }.toSet().size == THEMES.size)
        assertTrue(THEMES.none { it.id == SYSTEM_THEME })
    }
}
