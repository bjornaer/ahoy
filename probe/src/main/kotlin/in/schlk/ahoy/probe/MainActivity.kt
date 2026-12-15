package `in`.schlk.ahoy.probe

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.media.MediaScannerConnection
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kyant.taglib.TagLib
import java.io.File
import java.net.Inet4Address
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Build step 1 storage check. Each button logs PASS/FAIL; "Copy report" puts the log on the clipboard.
 * Checks: folders visible over USB, PC-copied files playable/renamable/deletable/taggable by path,
 * what survives uninstall (marker file), USB_STATE broadcast, Wi-Fi server reachability on SDK 37.
 */
class MainActivity : Activity() {
    private val root by lazy { @Suppress("DEPRECATION") externalMediaDirs[0] }
    private val songs by lazy { File(root, "Songs") }
    private lateinit var log: TextView
    private lateinit var files: LinearLayout
    private var player: MediaPlayer? = null
    private var server: ServerSocket? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        log = TextView(this).apply { setTextIsSelectable(true) }
        files = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            addView(button("List Songs/") { listSongs() })
            addView(button("USB / charging state") { usbState() })
            addView(button("Start Wi-Fi test server") { startServer() })
            addView(button("Copy report") { copyReport() })
            addView(files)
            addView(log)
        }
        setContentView(ScrollView(this).apply {
            addView(col)
            setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom); i
            }
        })
        setup()
    }

    private fun setup() {
        say("${Build.MANUFACTURER} ${Build.MODEL}, SDK ${Build.VERSION.SDK_INT}, target 37")
        say("root: $root")
        val dirs = listOf("Songs", "Playlists", ".incoming", ".trash").map { File(root, it) }
        dirs.forEach { say("mkdir ${it.name}: ${it.mkdirs() || it.isDirectory}") }
        val marker = File(root, "probe-marker.txt")
        if (marker.exists()) say("MARKER FOUND from earlier install: ${marker.readText()} -> folder survived")
        else { marker.writeText("written ${java.util.Date()}"); say("marker written (none before)") }
        scan(*(dirs + marker).toTypedArray())
        say("Now: copy audio from PC into Android/media/$packageName/Songs, then List Songs/.")
    }

    private fun listSongs() {
        files.removeAllViews()
        val list = songs.listFiles().orEmpty().sortedBy { it.name }
        say("Songs/: ${list.size} files")
        list.forEach { f ->
            files.addView(TextView(this).apply { text = "${f.name}  ${f.length()} B  read=${f.canRead()} write=${f.canWrite()}" })
            files.addView(LinearLayout(this).apply {
                addView(button("Play") { play(f) })
                addView(button("Tags") { tags(f, write = false) })
                addView(button("Tag+") { tags(f, write = true) })
                addView(button("Ren") { rename(f) })
                addView(button("Del") { say("DELETE ${f.name}: ${pf(f.delete())}"); scan(f); listSongs() })
            })
        }
    }

    private fun play(f: File) {
        player?.release()
        player = runCatching {
            MediaPlayer().apply { setDataSource(f.path); prepare(); start() }
        }.onFailure { say("PLAY ${f.name}: FAIL $it") }
            .onSuccess { say("PLAY ${f.name}: PASS (${it.duration} ms)") }.getOrNull()
    }

    private fun rename(f: File) {
        val dot = f.name.lastIndexOf('.').takeIf { it > 0 } ?: f.name.length
        val to = File(f.parentFile, f.name.substring(0, dot) + " (probe)" + f.name.substring(dot))
        say("RENAME ${f.name} -> ${to.name}: ${pf(f.renameTo(to))}")
        scan(f, to)
        listSongs()
    }

    private fun tags(f: File, write: Boolean) = runCatching {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            val props = TagLib.getAudioProperties(fd.dup().detachFd())
            val meta = TagLib.getMetadata(fd.dup().detachFd(), readPictures = false)!!
            val map = meta.propertyMap
            say("TAGS ${f.name}: title=${map["TITLE"]?.firstOrNull()} artist=${map["ARTIST"]?.firstOrNull()} " +
                "album=${map["ALBUM"]?.firstOrNull()} len=${props?.length}ms bitrate=${props?.bitrate}")
            if (write) {
                map["TITLE"] = arrayOf((map["TITLE"]?.firstOrNull() ?: f.nameWithoutExtension) + " [probe]")
                say("WRITE TITLE ${f.name}: ${pf(TagLib.savePropertyMap(fd.dup().detachFd(), map))}")
            }
        }
    }.onFailure { say("TAGS ${f.name}: FAIL $it") }

    private fun usbState() {
        val usb = sticky("android.hardware.usb.action.USB_STATE")
        if (usb == null) say("USB_STATE: missing (use charging fallback)")
        else say("USB_STATE: connected=${usb.getBooleanExtra("connected", false)} mtp=${usb.getBooleanExtra("mtp", false)} configured=${usb.getBooleanExtra("configured", false)}")
        val plugged = sticky(Intent.ACTION_BATTERY_CHANGED)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        say("charging source: ${when (plugged) { BatteryManager.BATTERY_PLUGGED_USB -> "USB"; BatteryManager.BATTERY_PLUGGED_AC -> "AC"; 0 -> "none"; else -> plugged }}")
    }

    private fun sticky(action: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(null, IntentFilter(action), Context.RECEIVER_EXPORTED)
        else registerReceiver(null, IntentFilter(action))

    private fun startServer() {
        val perm = "android.permission.ACCESS_LOCAL_NETWORK"
        // Starts even when denied, so the report shows whether inbound connections need the permission.
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            say("requesting $perm (server starts anyway; restart app after granting to retest)")
            requestPermissions(arrayOf(perm), 1)
        }
        if (server != null) return say("server already running")
        // Wi-Fi network's own address: "first private IPv4" can pick cellular (CGNAT 10.x) or emulator eth0.
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") val wifi = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        val ip = wifi?.let { cm.getLinkProperties(it) }?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }
            ?: return say("SERVER: no Wi-Fi IPv4 address")
        val s = runCatching { ServerSocket(8080, 50, ip) }.onFailure { say("SERVER bind: FAIL $it") }.getOrNull() ?: return
        server = s
        say("SERVER listening: open http://${ip.hostAddress}:8080 from the PC (local-network perm granted=${Build.VERSION.SDK_INT < 37 || checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED})")
        thread(isDaemon = true) {
            while (!s.isClosed) runCatching {
                s.accept().use { c ->
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\nAhoy probe OK\n".toByteArray())
                    runOnUiThread { say("SERVER: PASS, request from ${c.inetAddress.hostAddress}") }
                }
            }
        }
    }

    private fun copyReport() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ahoy probe", log.text))
        say("report copied")
    }

    /** MTP shows MediaStore, not the disk: rescan every changed path (old and new) or the PC sees ghosts. */
    private fun scan(vararg files: File) =
        MediaScannerConnection.scanFile(this, files.map { it.path }.toTypedArray(), null) { p, uri ->
            runOnUiThread { say("scanned $p -> ${uri ?: "removed from MediaStore"}") }
        }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; setOnClickListener { onClick() } }
    private fun pf(ok: Boolean) = if (ok) "PASS" else "FAIL"
    private fun say(msg: String) { log.append(msg + "\n"); android.util.Log.i("AhoyProbe", msg) }

    override fun onDestroy() {
        player?.release()
        server?.close()
        super.onDestroy()
    }
}
