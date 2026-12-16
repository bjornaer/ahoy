package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpotifyEmbedTest {
    @Test fun readsTrackAndPlaylistMetadataWithoutAuthentication() = runBlocking {
        val provider = SpotifyPlaylistProvider { url ->
            val entity = if ("/track/" in url) {
                """{"type":"track","name":"Never Gonna Give You Up","uri":"spotify:track:4PTG3Z6ehGkBFwjybzWkR8","title":"Never Gonna Give You Up","artists":[{"name":"Rick Astley"}],"duration":213573}"""
            } else {
                """{"type":"playlist","name":"Mix","title":"Mix","uri":"spotify:playlist:37i9dQZF1DWSw8liJZcPOI","trackList":[{"uri":"spotify:track:2gIQ32GVBpFkDb6lsIQK39","title":"The Monolith","subtitle":"Gabriél Ólafs","duration":272501}]}"""
            }
            """<html><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":$entity}},"status":200}}}</script></html>"""
        }
        val single = provider.listPlaylists(ProviderInput.Link("https://open.spotify.com/track/4PTG3Z6ehGkBFwjybzWkR8")).single()
        assertEquals("Never Gonna Give You Up", single.name)
        val track = provider.readTracks(single).toList().single()
        assertEquals(listOf("Rick Astley"), track.artists)
        assertEquals(213_573L, track.durationMs)

        val playlist = provider.listPlaylists(ProviderInput.Link("https://open.spotify.com/playlist/37i9dQZF1DWSw8liJZcPOI")).single()
        assertEquals("Mix", playlist.name)
        val item = provider.readTracks(playlist).toList().single()
        assertEquals("The Monolith", item.title)
        assertEquals(listOf("Gabriél Ólafs"), item.artists)
        assertEquals("https://open.spotify.com/track/2gIQ32GVBpFkDb6lsIQK39", item.pageUrl)
    }

    @Test fun reportsThePlaylistLengthWhenTheEmbedStopsAtAHundred() = runBlocking {
        val tracks = (1..100).joinToString(",") { """{"uri":"spotify:track:${it.toString().padStart(22, '0')}","title":"Song $it","subtitle":"Band","duration":200000}""" }
        val provider = SpotifyPlaylistProvider { url ->
            if ("/embed/" in url) {
                """<html><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":{"type":"playlist","title":"Long","uri":"spotify:playlist:37i9dQZF1DX4UtSsGT1Sbe","trackList":[$tracks]}}},"status":200}}}</script></html>"""
            } else {
                """<html><meta name="music:song_count" content="150"/></html>"""
            }
        }
        val playlist = provider.listPlaylists(ProviderInput.Link("https://open.spotify.com/playlist/37i9dQZF1DX4UtSsGT1Sbe")).single()
        assertEquals(100, playlist.trackCount)
        assertEquals(150, playlist.totalTracks)
    }

    @Test fun cleansOfficialYouTubeChannelSuffixes() {
        assertEquals("Rick Astley", cleanYouTubeChannel("Rick Astley - Topic"))
        assertEquals("Rick Astley", cleanYouTubeChannel("Rick AstleyVEVO"))
        assertEquals("Artist", cleanYouTubeChannel("Artist Official Channel"))
    }
}
