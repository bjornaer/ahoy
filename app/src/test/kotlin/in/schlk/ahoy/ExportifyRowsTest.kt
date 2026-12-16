package `in`.schlk.ahoy

import `in`.schlk.ahoy.importer.streaming.ProviderId
import `in`.schlk.ahoy.importer.streaming.RemoteTrack
import org.junit.Assert.assertEquals
import org.junit.Test

class ExportifyRowsTest {
    @Test
    fun csvRowsWithSpotifyUrisCountAsSpotifyTracks() {
        val row = RemoteTrack(title = "Vienna", artists = listOf("Billy Joel"), album = "The Stranger", durationMs = 214_000, isrc = null, remoteId = "spotify:track:4U45aEWtQhrm8A5mxPaFZ7")
        val wanted = row.wanted(ProviderId.FILE)
        assertEquals("SPOTIFY", wanted.source)
        assertEquals("https://open.spotify.com/track/4U45aEWtQhrm8A5mxPaFZ7", wanted.pageUrl)
    }

    @Test
    fun otherCsvRowsStayFileRows() {
        val row = RemoteTrack(title = "Song", artists = listOf("A"), album = null, durationMs = null, isrc = null, remoteId = null)
        assertEquals("FILE", row.wanted(ProviderId.FILE).source)
    }
}
