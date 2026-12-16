package `in`.schlk.ahoy

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import `in`.schlk.ahoy.library.DuplicateLabel
import `in`.schlk.ahoy.library.DuplicatePair
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Song
import kotlinx.coroutines.launch

/** Review likely duplicates one pair at a time. The user decides; Keep this one sends the other to Trash. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuplicatesScreen(library: Library, play: (List<String>, Int) -> Unit, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pairs by remember { mutableStateOf<List<DuplicatePair>?>(null) }
    var later by remember { mutableIntStateOf(0) } // "Decide later" skips past; the pair stays for next time
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) { pairs = library.duplicates() }
    val pair = pairs?.getOrNull(later)
    fun act(block: suspend () -> Unit) = scope.launch { block(); reload++ }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.duplicates)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                pairs == null -> Text(stringResource(R.string.checking))
                pair == null -> Text(stringResource(R.string.no_duplicates))
                else -> {
                    val labels = mapOf(DuplicateLabel.IDENTICAL to R.string.identical, DuplicateLabel.LIKELY to R.string.likely_duplicate, DuplicateLabel.SIMILAR to R.string.similar_name)
                    Text(stringResource(labels.getValue(pair.label)) + "  ·  ${later + 1}/${pairs!!.size}", style = MaterialTheme.typography.titleMedium)
                    val usesA by usedBy(library, pair.a)
                    val usesB by usedBy(library, pair.b)
                    // Identical file: preselect the copy in more playlists. Otherwise preselect nothing.
                    val pick = if (pair.label != DuplicateLabel.IDENTICAL || usesA.size == usesB.size) null else if (usesA.size > usesB.size) pair.a else pair.b
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((song, uses, other) in listOf(Triple(pair.a, usesA, pair.b), Triple(pair.b, usesB, pair.a))) {
                            SongCard(song, uses, preselected = pick == song, play = { play(listOf(song.id), 0) }, keep = { act { library.keepOne(song.id, other.id) } }, Modifier.weight(1f))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { act { library.keepBoth(pair.a.id, pair.b.id) } }, Modifier.weight(1f)) { Text(stringResource(R.string.keep_both)) }
                        OutlinedButton(onClick = { later++ }, Modifier.weight(1f), colors = onGradientButtonColors()) { Text(stringResource(R.string.decide_later)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun usedBy(library: Library, song: Song) = produceState(emptyList<String>(), song.id) { value = library.playlistNamesUsing(song.id) }

@Composable
private fun SongCard(song: Song, playlists: List<String>, preselected: Boolean, play: () -> Unit, keep: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val kbps = if (song.durationMs > 0) song.size * 8 / song.durationMs else 0 // bits per ms = kbit/s
    Card(modifier) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(song.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(song.artist.ifEmpty { stringResource(R.string.unknown_artist) }, maxLines = 1)
            Text(song.fileName, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${formatDuration(song.durationMs)} · ${song.format} · $kbps kbps · ${Formatter.formatShortFileSize(context, song.size)}", style = MaterialTheme.typography.bodySmall)
            Text(
                if (playlists.isEmpty()) stringResource(R.string.in_no_playlist) else playlists.joinToString(),
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            FilledIconButton(onClick = play) { Icon(Icons.Default.PlayArrow, stringResource(R.string.play)) }
            if (preselected) Button(onClick = keep, Modifier.fillMaxWidth()) { Text(stringResource(R.string.keep_this)) }
            else OutlinedButton(onClick = keep, Modifier.fillMaxWidth()) { Text(stringResource(R.string.keep_this)) }
        }
    }
}
