package `in`.schlk.ahoy.importer.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SpotifyUriTest {
    @Test fun acceptsCanonicalUrlsAndUris() {
        assertEquals("spotify:track:4GNcXTGWmnZ3ySrqvol3o4", spotifyUri("spotify:track:4GNcXTGWmnZ3ySrqvol3o4"))
        assertEquals("spotify:track:4GNcXTGWmnZ3ySrqvol3o4", spotifyUri("https://open.spotify.com/track/4GNcXTGWmnZ3ySrqvol3o4?si=abc"))
        assertEquals("spotify:playlist:37i9dQZF1DWSw8liJZcPOI", spotifyUri("https://open.spotify.com/playlist/37i9dQZF1DWSw8liJZcPOI"))
        assertEquals("spotify:track:4GNcXTGWmnZ3ySrqvol3o4", spotifyUri("https://open.spotify.com/intl-es/track/4GNcXTGWmnZ3ySrqvol3o4"))
    }

    @Test fun rejectsOtherHostsSchemesAndShapes() {
        for (value in listOf(
            "http://open.spotify.com/track/4GNcXTGWmnZ3ySrqvol3o4",
            "https://evil.example/track/4GNcXTGWmnZ3ySrqvol3o4",
            "https://open.spotify.com/album/4GNcXTGWmnZ3ySrqvol3o4",
            "spotify:track:short",
            "not a url",
        )) {
            assertThrows(value, IllegalArgumentException::class.java) { spotifyUri(value) }
        }
    }
}
