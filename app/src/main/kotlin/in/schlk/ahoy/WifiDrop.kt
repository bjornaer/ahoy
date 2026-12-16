package `in`.schlk.ahoy

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import `in`.schlk.ahoy.library.Library
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.UUID

/** Why a drop server stopped on its own; leaving the screen just cancels it. */
enum class DropStop { IDLE, TOO_MANY_TRIES }

/**
 * The Wi-Fi drop page (spec Facet B, Wi-Fi). A computer on the same network opens the page and uploads
 * songs, one per request, with the 6-digit code from the phone's screen. Uploads stream into `.incoming/`
 * and go through [ingest], which checks they are real audio and moves them into `Songs/`. The page can only
 * upload: there is no route that lists, downloads or deletes anything.
 */
class DropServer private constructor(
    private val socket: ServerSocket,
    private val incoming: File,
    val code: String,
    private val ingest: suspend (File) -> String,
    private val idleMs: Long,
) {
    val port: Int get() = socket.localPort
    private val connections: MutableSet<Socket> = Collections.synchronizedSet(mutableSetOf())
    private val handlers = Semaphore(MAX_CONNECTIONS)
    private val stop = CompletableDeferred<DropStop>()
    @Volatile private var lastActivity = System.currentTimeMillis()
    @Volatile private var wrongTries = 0

    /** Serves until it stops on its own (the reason is returned) or the caller is cancelled. Always closes the socket. */
    suspend fun run(): DropStop = coroutineScope {
        launch(Dispatchers.IO) {
            while (isActive) {
                val client = try { socket.accept() } catch (_: SocketException) { break }
                connections += client
                launch {
                    handlers.withPermit { client.use { runCatching { handle(it) } } }
                    connections -= client
                }
            }
        }
        launch {
            while (isActive) {
                delay(minOf(idleMs, 30_000))
                if (System.currentTimeMillis() - lastActivity >= idleMs) stop.complete(DropStop.IDLE)
            }
        }
        try {
            stop.await()
        } finally {
            // Blocking accept() and read() don't see coroutine cancellation; closing the sockets ends them.
            socket.close()
            synchronized(connections) { connections.toList() }.forEach { runCatching { it.close() } }
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = client.getInputStream().buffered()
        val output = client.getOutputStream()
        val request = readHead(input) ?: return output.respond(400, "Bad request")
        lastActivity = System.currentTimeMillis()
        when {
            request.method == "GET" && request.path == "/" -> output.respond(200, PAGE, "text/html; charset=utf-8")
            request.path == "/upload" && request.method == "PUT" -> upload(request, input, output)
            // Lets the page check the code before sending a file: a refused upload closes the connection
            // mid-body, which browsers report as a network error rather than as the reason.
            request.path == "/check" && request.method == "GET" -> if (codeAccepted(request, output)) output.respond(204, "")
            request.path in setOf("/", "/upload", "/check") -> output.respond(405, "Method not allowed")
            else -> output.respond(404, "Not found")
        }
    }

    // usableSpace ignores cache the system could free (StorageManager.getAllocatableBytes): that makes the
    // check stricter, never wrong, and keeps this class free of Android APIs so it runs in plain JVM tests.
    @SuppressLint("UsableSpace")
    private suspend fun upload(request: Head, input: InputStream, output: OutputStream) {
        // The code is checked before a single byte of the body is read.
        if (!codeAccepted(request, output)) return
        val name = safeImportName(runCatching { URLDecoder.decode(request.headers["x-ahoy-name"].orEmpty(), "UTF-8") }.getOrNull(), "")
        val extension = name.substringAfterLast('.', "").lowercase()
        if (name.isEmpty() || extension !in Library.AUDIO_EXTENSIONS) return output.respond(415, "Only audio files: ${Library.AUDIO_EXTENSIONS.joinToString()}")
        val length = request.headers["content-length"]?.toLongOrNull()?.takeIf { it in 1..MAX_UPLOAD_BYTES }
            ?: return output.respond(411, "A file size is required")
        incoming.mkdirs()
        if (incoming.usableSpace < length + FREE_SPACE_MARGIN) return output.respond(507, "Not enough space on the phone")

        // A neutral .part name while bytes arrive: nothing treats it as a song until it is complete.
        val part = File(incoming, "wifi-${UUID.randomUUID()}.part")
        try {
            withContext(Dispatchers.IO) {
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var left = length
                    while (left > 0) {
                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (read < 0) throw IOException("upload ended early")
                        out.write(buffer, 0, read)
                        left -= read
                        lastActivity = System.currentTimeMillis()
                    }
                }
            }
            val named = uniqueFile(incoming, name)
            if (!part.renameTo(named)) throw IOException("rename failed")
            val stored = try {
                ingest(named)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                named.delete() // ingest deletes what it rejects; this covers anything it left behind
                return output.respond(422, "Not a playable audio file")
            }
            output.respond(201, stored)
        } finally {
            part.delete()
        }
    }

    /** Answers 403 and counts the try when the code is wrong; the fifth wrong try stops the server. */
    private fun codeAccepted(request: Head, output: OutputStream): Boolean {
        val given = request.headers["x-ahoy-code"].orEmpty().toByteArray()
        if (MessageDigest.isEqual(given, code.toByteArray())) return true
        val tries = synchronized(this) { ++wrongTries }
        output.respond(403, "Wrong code")
        if (tries >= MAX_WRONG_TRIES) stop.complete(DropStop.TOO_MANY_TRIES)
        return false
    }

    companion object {
        const val PREFERRED_PORT = 8080
        const val IDLE_MS = 10 * 60_000L
        private const val MAX_WRONG_TRIES = 5
        private const val MAX_CONNECTIONS = 4
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_HEAD_BYTES = 16 * 1024
        private const val MAX_UPLOAD_BYTES = 2L shl 30
        private const val FREE_SPACE_MARGIN = 50L shl 20

        /** Binds to [address] only (the Wi-Fi one), on 8080 when free, else any port. */
        suspend fun open(address: InetAddress, incoming: File, ingest: suspend (File) -> String, idleMs: Long = IDLE_MS): DropServer =
            withContext(Dispatchers.IO) {
                val socket = runCatching { ServerSocket(PREFERRED_PORT, 16, address) }.getOrElse { ServerSocket(0, 16, address) }
                val code = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')
                DropServer(socket, incoming, code, ingest, idleMs)
            }
    }
}

/** The phone's IPv4 address on Wi-Fi, or null. The first site-local address can be mobile data or an emulator's eth0 (step 1). */
@Suppress("DEPRECATION") // allNetworks: the callback API would need a listener for a one-off lookup
fun wifiAddress(context: Context): Inet4Address? {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    return manager.allNetworks
        .filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        .firstNotNullOfOrNull { network -> manager.getLinkProperties(network)?.linkAddresses?.firstNotNullOfOrNull { it.address as? Inet4Address } }
}

private class Head(val method: String, val path: String, val headers: Map<String, String>)

/** Request line and headers, at most [MAX_HEAD_BYTES]; null if malformed or too long. */
private fun readHead(input: InputStream): Head? {
    val bytes = ByteArrayOutputStream()
    var matched = 0
    while (matched < 4) {
        val b = input.read()
        if (b < 0 || bytes.size() >= 16 * 1024) return null
        bytes.write(b)
        matched = if (b == "\r\n\r\n"[matched].code) matched + 1 else if (b == '\r'.code) 1 else 0
    }
    val lines = bytes.toString(Charsets.ISO_8859_1.name()).split("\r\n")
    val parts = lines.first().split(' ')
    if (parts.size != 3) return null
    val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
    return Head(parts[0], parts[1].substringBefore('?'), headers)
}

private fun OutputStream.respond(status: Int, body: String, type: String = "text/plain; charset=utf-8") {
    val bytes = body.toByteArray()
    val reason = when (status) { 200 -> "OK"; 201 -> "Created"; 204 -> "No Content"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
        405 -> "Method Not Allowed"; 411 -> "Length Required"; 415 -> "Unsupported Media Type"; 422 -> "Unprocessable Content"
        507 -> "Insufficient Storage"; else -> "Error" }
    write(("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n" +
        "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
        "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'\r\n\r\n").toByteArray())
    write(bytes)
    flush()
}

// One self-contained page: no external scripts, fonts or images, so it works on a network without internet.
private val PAGE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Ahoy: send songs</title>
<style>
body{font:16px system-ui,sans-serif;max-width:40rem;margin:2rem auto;padding:0 1rem;color:#1d1d1d}
#drop{border:3px dashed #888;border-radius:12px;padding:3rem 1rem;text-align:center;margin:1rem 0}
#drop.over{border-color:#0b6b57;background:#e7f5f0}
input[type=text]{font-size:1.4rem;letter-spacing:.3rem;width:9rem;padding:.3rem}
li{margin:.3rem 0} .ok{color:#0b6b57} .bad{color:#b3261e} small{color:#666}
</style></head><body>
<h1>Send songs to Ahoy</h1>
<p><label>Code shown on the phone: <input id="code" type="text" inputmode="numeric" maxlength="6" autocomplete="off"></label></p>
<div id="drop">Drop songs here, or <input id="pick" type="file" multiple accept=".mp3,.m4a,.aac,.flac,.ogg,.opus,.wav"></div>
<p><small>MP3, M4A, AAC, FLAC, Ogg, Opus and WAV. Keep the Ahoy screen open on the phone while songs upload.</small></p>
<ul id="list"></ul>
<script>
const drop=document.getElementById('drop'),list=document.getElementById('list'),code=document.getElementById('code');
code.oninput=()=>{verified=false;};
const queue=[];let busy=false,verified=false;
const kinds=['mp3','m4a','aac','flac','ogg','opus','wav'];
function add(files){for(const f of files){const li=document.createElement('li');list.appendChild(li);
 if(!kinds.includes(f.name.split('.').pop().toLowerCase())){li.className='bad';li.textContent=f.name+': not an audio file Ahoy plays';continue;}
 li.textContent=f.name+': waiting';queue.push([f,li]);}next();}
function fail(msg){queue.forEach(([,l])=>{l.className='bad';l.textContent=l.textContent.split(':')[0]+': '+msg});queue.length=0;busy=false;}
function next(){if(busy||!queue.length)return;busy=true;
 if(!verified){fetch('/check',{headers:{'X-Ahoy-Code':code.value.trim()}}).then(r=>{
   if(r.status==204){verified=true;busy=false;next();}else fail(r.status==403?'wrong code, check the phone (5 wrong tries stop the page)':'the phone refused ('+r.status+')');
  }).catch(()=>fail('cannot reach the phone. Is the Ahoy screen still open?'));return;}
 const [f,li]=queue.shift();
 const x=new XMLHttpRequest();x.open('PUT','/upload');x.setRequestHeader('X-Ahoy-Code',code.value.trim());
 x.setRequestHeader('X-Ahoy-Name',encodeURIComponent(f.name));
 x.upload.onprogress=e=>{if(e.lengthComputable)li.textContent=f.name+': '+Math.round(100*e.loaded/e.total)+'%';};
 x.onload=()=>{const ok=x.status==201;li.className=ok?'ok':'bad';li.textContent=f.name+': '+(ok?'added as '+x.responseText:x.responseText);
  busy=false;next();};
 x.onerror=()=>{li.className='bad';li.textContent=f.name+': connection lost. Is the Ahoy screen still open?';busy=false;next();};
 x.send(f);}
drop.ondragover=e=>{e.preventDefault();drop.classList.add('over');};
drop.ondragleave=()=>drop.classList.remove('over');
drop.ondrop=e=>{e.preventDefault();drop.classList.remove('over');add(e.dataTransfer.files);};
document.getElementById('pick').onchange=e=>add(e.target.files);
</script></body></html>
"""

private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/**
 * The Wi-Fi tab. The server lives exactly as long as this panel is on screen: leaving the screen or the tab
 * cancels it (spec: "stops when the user leaves the screen"). Android 17 blocks inbound connections from the
 * local network without ACCESS_LOCAL_NETWORK (step 1, phone), so the page is useless until it is granted.
 */
@Composable
internal fun WifiDropPanel(library: Library) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(Build.VERSION.SDK_INT < 37 || ContextCompat.checkSelfPermission(context, LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED)
    }
    var asked by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it; asked = true }
    var address by remember { mutableStateOf(wifiAddress(context)) }
    var session by remember { mutableIntStateOf(0) }
    var server by remember { mutableStateOf<DropServer?>(null) }
    var stopped by remember { mutableStateOf<DropStop?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { if (!granted && !asked) permission.launch(LOCAL_NETWORK) }
    // Coming back from app settings, or after switching Wi-Fi in quick settings: both change under us.
    LifecycleResumeEffect(Unit) {
        granted = granted || ContextCompat.checkSelfPermission(context, LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        if (address == null) address = wifiAddress(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(granted, address, session) {
        stopped = null
        failure = null
        val ip = address
        if (!granted || ip == null) return@LaunchedEffect
        val opened = try {
            DropServer.open(ip, library.root.incoming, ingest = { library.ingest(it, null).fileName })
        } catch (e: IOException) {
            failure = e.message ?: e.javaClass.simpleName
            return@LaunchedEffect
        }
        server = opened
        try {
            stopped = opened.run()
        } finally {
            server = null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val running = server
        when {
            address == null -> {
                Text(stringResource(R.string.wifi_no_network), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { address = wifiAddress(context) }) { Text(stringResource(R.string.check_again)) }
            }
            !granted -> {
                Text(stringResource(R.string.wifi_permission_needed), style = MaterialTheme.typography.titleMedium)
                // After two denials Android stops showing the prompt and launch() returns "denied" at once
                // (found on the phone), so the button goes to app settings instead.
                val activity = LocalActivity.current
                OutlinedButton(onClick = {
                    val canAsk = activity == null || ActivityCompat.shouldShowRequestPermissionRationale(activity, LOCAL_NETWORK)
                    if (canAsk) permission.launch(LOCAL_NETWORK)
                    else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }) { Text(stringResource(R.string.allow)) }
            }
            failure != null || stopped != null -> {
                Text(
                    when (stopped) {
                        DropStop.IDLE -> stringResource(R.string.wifi_stopped_idle)
                        DropStop.TOO_MANY_TRIES -> stringResource(R.string.wifi_stopped_tries)
                        null -> stringResource(R.string.wifi_failed, failure.orEmpty())
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Button(onClick = { session++ }) { Text(stringResource(R.string.start_again)) }
            }
            running != null -> {
                Text(stringResource(R.string.wifi_open_page))
                SelectionContainer {
                    Text("http://${address?.hostAddress}:${running.port}", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                }
                Text(stringResource(R.string.wifi_code, running.code.chunked(3).joinToString(" ")), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.wifi_keep_open), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.wifi_trusted_network), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            else -> LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
