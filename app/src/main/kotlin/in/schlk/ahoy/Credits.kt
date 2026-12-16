package `in`.schlk.ahoy

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.library.Library
import `in`.schlk.ahoy.library.Song

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreditsScreen(library: Library, back: () -> Unit) {
    val songs by library.songs.collectAsStateWithLifecycle(emptyList())
    val credits = songs.filter { it.source != null || it.credit != null || it.licenceUrl != null || it.sourceUrl != null }
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.credits)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding())) {
            if (credits.isEmpty()) item { Text(stringResource(R.string.no_credits), Modifier.padding(24.dp)) }
            items(credits, key = { it.id }) { song ->
                ListItem(
                    colors = rowColors(),
                    overlineContent = { Text(song.source.orEmpty()) },
                    headlineContent = { Text(song.title, maxLines = 1) },
                    supportingContent = { Text(listOfNotNull(song.artist.ifEmpty { null }, song.credit, song.licenceUrl).joinToString(" · ")) },
                )
            }
        }
    }
}

@Composable
fun SongDetailsDialog(song: Song, onFindDetails: () -> Unit, onDone: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(song.title) },
        text = {
            Column {
                Text(song.artist.ifEmpty { stringResource(R.string.unknown_artist) })
                song.source?.let { Text("${stringResource(R.string.source)}: $it") }
                song.credit?.let { Text("${stringResource(R.string.credit)}: $it") }
                song.sourceUrl?.let { url ->
                    TextButton(onClick = { uriHandler.openUri(url) }) { Text(stringResource(R.string.source_page)) }
                }
                song.licenceUrl?.let { url ->
                    TextButton(onClick = { uriHandler.openUri(url) }) { Text(stringResource(R.string.licence)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.done)) } },
        dismissButton = { TextButton(onClick = onFindDetails) { Text(stringResource(R.string.find_details)) } },
    )
}
