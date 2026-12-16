package `in`.schlk.ahoy

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** null = no sticky USB_STATE (not a public API): we just don't know, and never block on it. */
private data class Usb(val connected: Boolean, val mtp: Boolean)

private enum class Computer(val label: Int) { WINDOWS(R.string.windows), MAC(R.string.mac), LINUX(R.string.linux) }

/** Import from a computer (spec Facet B): a Wi-Fi drop page, or the cable steps. Songs that arrive either way are listed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportScreen(library: Library, back: () -> Unit, done: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var usb by remember { mutableStateOf<Usb?>(null) }
    var computer by rememberSaveable { mutableStateOf(Computer.WINDOWS) }
    // Wi-Fi first: it works the same from any computer, while a Mac needs an extra tool for the cable (spec).
    var wifi by rememberSaveable { mutableStateOf(true) }
    val openedAt = rememberSaveable { System.currentTimeMillis() }
    val songs by library.songs.collectAsStateWithLifecycle(emptyList())
    val arrived = songs.filter { it.addedAt >= openedAt }.sortedByDescending { it.addedAt }

    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                usb = Usb(i.getBooleanExtra("connected", false), i.getBooleanExtra("mtp", false))
            }
        }
        // Sticky: delivers the current state at once, then every change.
        ContextCompat.registerReceiver(context, receiver, IntentFilter("android.hardware.usb.action.USB_STATE"), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    // Songs dropped over MTP don't tell the app; look every 2 s. A file is added once its size holds still.
    LaunchedEffect(Unit) { while (true) { library.scan(settle = true); delay(2_000) } }

    Scaffold(containerColor = Color.Transparent, topBar = {
        TopAppBar(
            colors = barColors(),
            title = { Text(stringResource(R.string.import_from_computer)) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                PrimaryTabRow(selectedTabIndex = if (wifi) 1 else 0, containerColor = Color.Transparent) {
                    Tab(selected = !wifi, onClick = { wifi = false }, text = { Text(stringResource(R.string.tab_cable)) })
                    Tab(selected = wifi, onClick = { wifi = true }, text = { Text(stringResource(R.string.tab_wifi)) })
                }
            }
            if (wifi) {
                item { WifiDropPanel(library) }
            } else {
                item {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        Computer.entries.forEachIndexed { i, c ->
                            SegmentedButton(computer == c, { computer = c }, SegmentedButtonDefaults.itemShape(i, Computer.entries.size)) { Text(stringResource(c.label)) }
                        }
                    }
                }
                item {
                    val state = usb
                    Text(
                        stringResource(
                            when {
                                state == null -> R.string.usb_unknown
                                !state.connected -> R.string.usb_plug_in
                                !state.mtp -> R.string.usb_turn_on_transfer
                                else -> R.string.usb_ready
                            },
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (state != null && state.connected && !state.mtp) {
                        OutlinedButton(onClick = { openUsbSettings(context) }, Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.open_usb_settings)) }
                    }
                }
                item { ComputerSteps(computer, context) }
            }
            item {
                Button(onClick = { scope.launch { library.refresh(); done() } }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.done)) }
            }
            item { Text(stringResource(R.string.arrived, arrived.size), style = MaterialTheme.typography.titleSmall) }
            items(arrived, key = { it.id }) { song ->
                ListItem(colors = rowColors(), headlineContent = { Text(song.title, maxLines = 1) }, supportingContent = { Text(song.fileName, maxLines = 1) })
            }
        }
    }
}

@Composable
private fun ComputerSteps(computer: Computer, context: Context) {
    val folder = "Android/media/${context.packageName}/Songs"
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (computer) {
            Computer.WINDOWS -> Text(stringResource(R.string.steps_windows, folder))
            Computer.MAC -> Text(stringResource(R.string.steps_mac, folder))
            Computer.LINUX -> {
                val command = "cp ~/Music/*.mp3 /run/user/\$UID/gvfs/mtp*/*/$folder/"
                Text(stringResource(R.string.steps_linux, folder))
                Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("command", command))
                }) { Text(stringResource(R.string.copy)) }
            }
        }
    }
}

/** No public intent for USB preferences: try the Settings screen behind the USB notification, else main Settings. */
private fun openUsbSettings(context: Context) {
    val usb = Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$UsbDetailsActivity"))
    runCatching { context.startActivity(usb) }.onFailure { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
}
