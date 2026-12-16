package `in`.schlk.ahoy

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import `in`.schlk.ahoy.importer.streaming.SpotifyDeviceAuth
import `in`.schlk.ahoy.importer.streaming.SpotifyDeviceAuthorization
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SpotifyPairingCard(auth: SpotifyDeviceAuth) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var paired by remember { mutableStateOf(auth.hasSavedAccount()) }
    var device by remember { mutableStateOf<SpotifyDeviceAuthorization?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val expiredMessage = stringResource(R.string.spotify_pair_expired)

    LaunchedEffect(device) {
        val current = device ?: return@LaunchedEffect
        val expiresAt = System.currentTimeMillis() + current.expiresInSeconds * 1000L
        while (System.currentTimeMillis() < expiresAt) {
            try {
                val poll = auth.poll(current)
                if (poll.connected) {
                    paired = true
                    device = null
                    error = null
                    return@LaunchedEffect
                }
                delay(poll.retryAfterSeconds * 1000L)
            } catch (e: Exception) {
                error = e.message
                return@LaunchedEffect
            }
        }
        error = expiredMessage
    }

    Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            if (paired) {
                Text(stringResource(R.string.spotify_paired), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = {
                    auth.disconnect()
                    paired = false
                }) { Text(stringResource(R.string.disconnect)) }
            } else {
                Text(stringResource(R.string.spotify_pair_explanation))
                Row {
                    OutlinedButton(
                        enabled = !busy && device == null,
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    device = auth.begin()
                                } catch (e: Exception) {
                                    error = e.message
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text(stringResource(if (busy) R.string.checking else R.string.pair_spotify)) }
                    device?.let {
                        TextButton(onClick = { uriHandler.openUri(it.verificationUrlComplete) }) {
                            Text(stringResource(R.string.open_pairing_page))
                        }
                    }
                }
                device?.let {
                    Text(stringResource(R.string.spotify_pair_code, it.userCode), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.spotify_pair_waiting))
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}
