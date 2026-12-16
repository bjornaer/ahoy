package `in`.schlk.ahoy

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private class Preview(val id: String, val name: String, val top: Color, val bottom: Color, val accent: Color, val onAccent: Color, val text: Color)

/** Grid of theme cards: System first, then every entry of [THEMES]. Each card draws its own colours. */
@Composable
fun ThemePicker(selected: String, onSelect: (String) -> Unit) {
    val system = systemPreview()
    val cards = listOf(
        Preview(SYSTEM_THEME, stringResource(R.string.theme_system), system.top, system.bottom, system.scheme.primary, system.scheme.onPrimary, system.scheme.onBackground),
    ) + THEMES.map { Preview(it.id, it.name, it.gradientStart, it.gradientEnd, it.accent, it.surface, it.text) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in cards.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (card in row) ThemeCard(card, card.id == selected, Modifier.weight(1f)) { onSelect(card.id) }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ThemeCard(card: Preview, isSelected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .aspectRatio(0.8f)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(card.top, card.bottom)))
            .border(if (isSelected) 3.dp else 1.dp, if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
            .semantics { selected = isSelected }
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(10.dp),
    ) {
        if (isSelected) {
            Icon(Icons.Default.Check, null, tint = card.text, modifier = Modifier.align(Alignment.TopEnd).size(20.dp))
        }
        Box(Modifier.align(Alignment.Center).size(36.dp).clip(CircleShape).background(card.accent), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.PlayArrow, null, tint = card.onAccent, modifier = Modifier.size(22.dp))
        }
        Text(
            card.name,
            color = card.text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
        )
    }
}
