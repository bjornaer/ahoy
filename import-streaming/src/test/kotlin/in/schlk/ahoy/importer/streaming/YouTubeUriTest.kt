package `in`.schlk.ahoy.importer.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class YouTubeUriTest {
    @Test fun acceptsOrdinaryVideoAndPlaylistHosts() {
        assertEquals("https://www.youtube.com/watch?v=abc", checkedYouTubeUrl("https://www.youtube.com/watch?v=abc").toString())
        assertEquals("https://music.youtube.com/playlist?list=abc", checkedYouTubeUrl("https://music.youtube.com/playlist?list=abc").toString())
        assertEquals("https://youtu.be/abc", checkedYouTubeUrl("https://youtu.be/abc").toString())
        assertEquals("https://www.youtube.com/shorts/abc", checkedYouTubeUrl("https://www.youtube.com/shorts/abc").toString())
    }

    @Test fun cleansDuplicateArtistAndOfficialVideoNoise() {
        assertEquals("Never Gonna Give You Up (4K Remaster)", cleanYouTubeTitle("Rick Astley - Never Gonna Give You Up (Official Video) (4K Remaster)", "Rick Astley"))
        assertEquals("Song (Live)", cleanYouTubeTitle("Song [Lyrics] (Live)", "Artist"))
    }

    @Test fun rejectsChannelsOtherHostsAndHttp() {
        for (value in listOf(
            "http://www.youtube.com/watch?v=abc",
            "https://evil.example/watch?v=abc",
            "https://www.youtube.com/@ahoy",
            "https://www.youtube.com/",
            "not a url",
        )) {
            assertThrows(value, IllegalArgumentException::class.java) { checkedYouTubeUrl(value) }
        }
    }
}
