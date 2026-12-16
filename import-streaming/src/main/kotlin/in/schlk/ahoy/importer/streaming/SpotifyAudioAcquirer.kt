package `in`.schlk.ahoy.importer.streaming

import `in`.schlk.ahoy.downloader.DownloadRequest
import `in`.schlk.ahoy.downloader.download
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private val SPOTIFY_CDN_HOSTS = setOf(".spotifycdn.com", ".scdn.co", "audio-ak-spotify-com.akamaized.net")
private val AUDIO_IV = byteArrayOf(
    0x72, 0xe0.toByte(), 0x67, 0xfb.toByte(), 0xdd.toByte(), 0xcb.toByte(), 0xcf.toByte(), 0x77,
    0xeb.toByte(), 0xe8.toByte(), 0xbc.toByte(), 0x64, 0x3f, 0x63, 0x0d, 0x93.toByte(),
)

class SpotifyAudioAcquirer(private val auth: SpotifyDeviceAuth) : AudioAcquirer {
    override val id = ProviderId.SPOTIFY

    override suspend fun acquire(track: RemoteTrack, incomingDir: File): Acquired = withContext(Dispatchers.IO) {
        val remoteId = track.remoteId ?: return@withContext Acquired.Unavailable("This track has no Spotify ID")
        incomingDir.mkdirs()
        val part = File(incomingDir, "spotify-${remoteId.substringAfterLast(':')}.part")
        val output = File(incomingDir, safeTrackFileName(track))
        try {
            val resolved = SpotifySession.call(auth) { SpotifyNative.resolve(remoteId) }
            val urls = resolved.getJSONArray("urls").let { items ->
                (0 until items.length()).map { items.getString(it) }.filter(::allowedCdnUrl)
            }
            if (urls.isEmpty()) return@withContext Acquired.Unavailable("Spotify returned no supported HTTPS audio URL")
            var failure: Exception? = null
            for (url in urls) {
                try {
                    download(DownloadRequest(url, SPOTIFY_CDN_HOSTS), part)
                    decryptOgg(part, output, resolved.getString("key"))
                    part.delete()
                    return@withContext Acquired.Saved(output)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
            }
            Acquired.Unavailable(failure?.message ?: "Spotify audio is unavailable")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            output.delete()
            Acquired.Unavailable(e.message ?: "Spotify audio is unavailable")
        }
    }
}

internal fun allowedCdnUrl(raw: String): Boolean {
    val uri = try { URI(raw) } catch (_: Exception) { return false }
    val host = uri.host?.lowercase() ?: return false
    return uri.scheme == "https" && SPOTIFY_CDN_HOSTS.any { allowed ->
        if (allowed.startsWith('.')) host.endsWith(allowed) else host == allowed
    }
}

internal fun decryptOgg(encrypted: File, output: File, keyHex: String) {
    output.delete()
    val key = keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    require(key.size == 16) { "Invalid Spotify audio key" }
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(AUDIO_IV))
    var skip = 0xA7
    fun write(bytes: ByteArray?, stream: java.io.OutputStream) {
        if (bytes == null) return
        val drop = minOf(skip, bytes.size)
        skip -= drop
        if (drop < bytes.size) stream.write(bytes, drop, bytes.size - drop)
    }
    try {
        encrypted.inputStream().buffered().use { input ->
            output.outputStream().buffered().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    write(cipher.update(buffer, 0, read), stream)
                }
                write(cipher.doFinal(), stream)
            }
        }
        require(skip == 0) { "Spotify audio is too short" }
        val signature = output.inputStream().use { input -> ByteArray(4).also { input.read(it) } }
        require(signature.toString(Charsets.US_ASCII) == "OggS") { "Decrypted Spotify audio is not Ogg Vorbis" }
    } catch (e: Exception) {
        output.delete()
        throw e
    }
}

private fun safeTrackFileName(track: RemoteTrack): String {
    val raw = "${track.artists.joinToString(", ")} - ${track.title}".trim().ifEmpty { "Spotify track" }
    val out = StringBuilder()
    for (char in raw) {
        val clean = if (char in "/\\:*?\"<>|" || char < ' ') '_' else char
        if ((out.toString() + clean).toByteArray(Charsets.UTF_8).size > 160) break
        out.append(clean)
    }
    return "${out.toString().trim().ifEmpty { "Spotify track" }}.ogg"
}
