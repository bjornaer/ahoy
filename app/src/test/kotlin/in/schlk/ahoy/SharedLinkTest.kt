package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedLinkTest {
    @Test
    fun picksTheUrlOutOfAppShareText() {
        assertEquals(
            SharedLink(ImportService.SPOTIFY, "https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC?si=abc"),
            sharedLinkFrom("Listen to Never Gonna Give You Up on Spotify: https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC?si=abc"),
        )
        assertEquals(ImportService.YOUTUBE, sharedLinkFrom("https://youtu.be/dQw4w9WgXcQ?si=x")?.service)
        assertEquals(ImportService.YOUTUBE, sharedLinkFrom("https://music.youtube.com/watch?v=dQw4w9WgXcQ")?.service)
    }

    @Test
    fun ignoresOtherSitesAndLookalikes() {
        assertNull(sharedLinkFrom("just some text"))
        assertNull(sharedLinkFrom("https://example.com/watch?v=1"))
        assertNull(sharedLinkFrom("https://notyoutube.com/watch?v=1"))
        assertNull(sharedLinkFrom("https://open.spotify.com.evil.example/track/x"))
    }
}
