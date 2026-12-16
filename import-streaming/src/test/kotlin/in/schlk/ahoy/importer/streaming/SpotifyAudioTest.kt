package `in`.schlk.ahoy.importer.streaming

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SpotifyAudioTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun decryptsSpotifyCtrAndRemovesCustomOggHeader() {
        val key = ByteArray(16) { it.toByte() }
        val iv = byteArrayOf(
            0x72, 0xe0.toByte(), 0x67, 0xfb.toByte(), 0xdd.toByte(), 0xcb.toByte(), 0xcf.toByte(), 0x77,
            0xeb.toByte(), 0xe8.toByte(), 0xbc.toByte(), 0x64, 0x3f, 0x63, 0x0d, 0x93.toByte(),
        )
        val ogg = "OggS".toByteArray() + ByteArray(20_000) { (it % 251).toByte() }
        val plain = ByteArray(0xA7) + ogg
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = tmp.newFile("encrypted.part").apply { writeBytes(cipher.doFinal(plain)) }
        val output = File(tmp.root, "song.ogg")
        decryptOgg(encrypted, output, key.joinToString("") { "%02x".format(it) })
        assertArrayEquals(ogg, output.readBytes())
        assertTrue(output.readBytes().copyOf(4).toString(Charsets.US_ASCII) == "OggS")
    }

    @Test fun acceptsOnlyKnownHttpsCdnHosts() {
        assertTrue(allowedCdnUrl("https://audio-cf.spotifycdn.com/audio/abc"))
        assertTrue(allowedCdnUrl("https://audio4-fa.scdn.co/audio/abc"))
        assertTrue(allowedCdnUrl("https://audio-ak-spotify-com.akamaized.net/audio/abc"))
        assertFalse(allowedCdnUrl("http://audio-cf.spotifycdn.com/audio/abc"))
        assertFalse(allowedCdnUrl("https://spotifycdn.com.evil.example/audio/abc"))
        assertFalse(allowedCdnUrl("https://evil.example/audio/abc"))
    }
}
