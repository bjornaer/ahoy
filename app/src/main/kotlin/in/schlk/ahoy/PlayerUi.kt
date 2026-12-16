// Media3 Compose widgets and ResolvingDataSource are marked unstable; pinned to 1.11.1, revisit on upgrade.
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package `in`.schlk.ahoy

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.ui.compose.material3.buttons.NextButton
import androidx.media3.ui.compose.material3.buttons.PlayPauseButton
import androidx.media3.ui.compose.material3.buttons.PreviousButton
import androidx.media3.ui.compose.material3.buttons.RepeatButton
import androidx.media3.ui.compose.material3.buttons.ShuffleButton
import androidx.media3.ui.compose.material3.indicator.PositionAndDurationText
import androidx.media3.ui.compose.material3.indicator.ProgressSlider

/** Ids only: the service fills in the rest (see PlaybackService.onAddMediaItems). */
fun playSongs(player: Player, ids: List<String>, index: Int) {
    player.setMediaItems(ids.map { MediaItem.Builder().setMediaId(it).build() }, index, 0)
    player.prepare()
    player.play()
}

class PlayerSnapshot(val hasQueue: Boolean, val now: MediaMetadata, val queue: List<MediaMetadata>, val currentIndex: Int)

/** Recomposes the caller on any player change. Position is not in here: Media3's widgets poll it themselves. */
@Composable
fun rememberPlayerSnapshot(player: Player): PlayerSnapshot {
    var version by remember(player) { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { version++ }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return remember(player, version) {
        PlayerSnapshot(
            hasQueue = player.mediaItemCount > 0,
            now = player.mediaMetadata,
            queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaMetadata },
            currentIndex = player.currentMediaItemIndex,
        )
    }
}

@Composable
private fun Artwork(meta: MediaMetadata, modifier: Modifier) {
    val bitmap = remember(meta.artworkData) {
        meta.artworkData?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    val shaped = modifier.clip(RoundedCornerShape(12.dp))
    if (bitmap != null) Image(bitmap, null, shaped, contentScale = ContentScale.Crop)
    else Box(shaped.background(MaterialTheme.colorScheme.surfaceVariant))
}

/** Play/pause on an accent disc; the icon takes the surface colour (onPrimary). */
@Composable
private fun AccentPlayPause(player: Player) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
        PlayPauseButton(player)
    }
}

@Composable
fun MiniPlayer(player: Player, open: () -> Unit, modifier: Modifier = Modifier) {
    val snap = rememberPlayerSnapshot(player)
    Surface(color = MaterialTheme.colorScheme.surface, modifier = modifier) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = open).padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Artwork(snap.now, Modifier.size(44.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(snap.now.title?.toString().orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Text(snap.now.artist?.toString() ?: stringResource(R.string.unknown_artist), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
            AccentPlayPause(player)
            NextButton(player)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(player: Player, back: () -> Unit) {
    val snap = rememberPlayerSnapshot(player)
    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.now_playing)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 24.dp)) {
            Artwork(snap.now, Modifier.fillMaxWidth(0.7f).aspectRatio(1f).align(Alignment.CenterHorizontally))
            Text(snap.now.title?.toString().orEmpty(), style = MaterialTheme.typography.titleLarge, maxLines = 2, modifier = Modifier.padding(top = 16.dp))
            Text(snap.now.artist?.toString() ?: stringResource(R.string.unknown_artist), style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            ProgressSlider(player, Modifier.fillMaxWidth().padding(top = 8.dp))
            PositionAndDurationText(player)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                ShuffleButton(player)
                PreviousButton(player)
                AccentPlayPause(player)
                NextButton(player)
                // Media3 default cycles off -> one -> all; spec and most players go off -> all -> one.
                RepeatButton(player, Modifier, listOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE))
            }
            Text(stringResource(R.string.queue), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            val queueState = rememberLazyListState()
            LaunchedEffect(snap.currentIndex) { if (snap.currentIndex >= 0) queueState.animateScrollToItem(snap.currentIndex) }
            LazyColumn(Modifier.weight(1f), state = queueState) {
                itemsIndexed(snap.queue) { index, meta ->
                    val current = index == snap.currentIndex
                    ListItem(
                        headlineContent = { Text(meta.title?.toString().orEmpty(), maxLines = 1, fontWeight = if (current) FontWeight.Bold else null) },
                        supportingContent = { Text(meta.artist?.toString() ?: stringResource(R.string.unknown_artist), maxLines = 1) },
                        colors = if (!current) rowColors() else ListItemDefaults.colors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            headlineColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            supportingColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                        modifier = Modifier.clickable { player.seekTo(index, 0); player.play() },
                    )
                }
            }
        }
    }
}
