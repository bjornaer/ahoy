package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportProvidersTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(name: String, text: String) = tmp.newFile(name).apply { writeText(text) }

    private suspend fun read(provider: PlaylistProvider, file: File, playlist: Int = 0): Pair<List<RemotePlaylist>, List<RemoteTrack>> {
        val playlists = provider.listPlaylists(ProviderInput.ExportFile(file))
        return playlists to provider.readTracks(playlists[playlist]).toList()
    }

    @Test fun csvReadsAliasesQuotedFieldsAndDurations() = runBlocking {
        val csv = tmp.newFile("export.csv")
        csv.writeText("\uFEFFTrack Name,\"Artist Name(s)\",Album Name,Duration (ms),ISRC,Track Uri\r\n" +
            "\"Song, with comma\",\"Artist \"\"A\"\";Second\",\"Album\nName\",200123,USRC1,spotify:track:abc\r\n" +
            "Second,Artist,Album,03:20,,\r\n")
        val (playlists, tracks) = read(CsvPlaylistProvider(), csv)
        assertEquals(listOf("export"), playlists.map { it.name })
        assertEquals(2, playlists.single().trackCount)
        assertEquals("Song, with comma", tracks[0].title)
        assertEquals(listOf("Artist \"A\"", "Second"), tracks[0].artists)
        assertEquals("Album\nName", tracks[0].album)
        assertEquals(200_123L, tracks[0].durationMs)
        assertEquals("USRC1", tracks[0].isrc)
        assertEquals("spotify:track:abc", tracks[0].remoteId)
        assertEquals(200_000L, tracks[1].durationMs)
        assertNull(tracks[1].isrc)
    }

    @Test fun exportifyInAnotherLanguageIsReadByColumnPosition() = runBlocking {
        // First rows of a real German Exportify export.
        val csv = file("un_cortadito_por_favor.csv",
            "\"Track-URI\",\"Track-Name\",\"Künstler-URI(s)\",\"Künstlername(n)\",\"Album-URI\",\"Album-Name\",\"Album-Künstler-URI(s)\",\"Album-Künstlername(n)\",\"Veröffentlichungsdatum des Albums\",\"Album-Bild-URL\",\"Disc-Nummer\",\"Track-Nummer\",\"Track-Dauer (ms)\",\"Track-Vorschau-URL\",\"Explizit\",\"Beliebtheit\",\"ISRC\",\"Hinzugefügt von\",\"Hinzugefügt am\"\n" +
            "\"spotify:track:6Z28jkgBWmVnaQgGRo77po\",\"Rompí\",\"spotify:artist:2mOfSQosQk4GNspOTIPx7a\",\"Sofía Alvez\",\"spotify:album:6hwgsxyih8Ybve0RDkoQlZ\",\"Ventilar\",\"spotify:artist:2mOfSQosQk4GNspOTIPx7a\",\"Sofía Alvez\",\"2018-06-28\",\"https://i.scdn.co/image/x\",\"1\",\"4\",\"92124\",\"\",\"false\",\"40\",\"UYA111800004\",\"\",\"2024-01-01T00:00:00Z\"\n")
        val (playlists, tracks) = read(CsvPlaylistProvider(), csv)
        assertEquals(listOf("un_cortadito_por_favor"), playlists.map { it.name })
        assertEquals("Rompí", tracks.single().title)
        assertEquals(listOf("Sofía Alvez"), tracks.single().artists)
        assertEquals("Ventilar", tracks.single().album)
        assertEquals(92_124L, tracks.single().durationMs)
        assertEquals("UYA111800004", tracks.single().isrc)
        assertEquals("spotify:track:6Z28jkgBWmVnaQgGRo77po", tracks.single().remoteId)
    }

    @Test fun m3uReadsExtinfFilenameFallbackAndAhoyMissingLines() = runBlocking {
        val m3u = file("mix.m3u8", """
            #EXTM3U
            #EXTINF:200.5,Artist - First song
            https://example.invalid/audio/first.mp3
            # a comment
            C:\Music\Artist - Fallback.flac
            # missing: Other Artist - Missing song
        """.trimIndent())
        val (_, tracks) = read(M3uPlaylistProvider(), m3u)
        assertEquals(listOf("First song", "Fallback", "Missing song"), tracks.map { it.title })
        assertEquals(listOf("Artist", "Artist", "Other Artist"), tracks.map { it.artists.single() })
        assertEquals(200_500L, tracks[0].durationMs)
        assertNull(tracks[1].durationMs)
        assertNull(tracks[2].durationMs)
    }

    @Test fun spotifyJsonSelectsOneOfSeveralPlaylists() = runBlocking {
        val json = file("Playlist1.json", """
            {"playlists":[
              {"name":"One","items":[
                {"track":{"trackName":"First","artistName":"Artist","albumName":"Album","trackUri":"spotify:track:abc"}},
                {"track":null}
              ]},
              {"name":"Two","items":[
                {"track":{"trackName":"Second","artistName":"Someone","albumName":null,"trackUri":"spotify:track:def"}},
                {"track":{"trackName":"Local","artistName":"Phone","albumName":"Files","trackUri":"spotify:local:path"}}
              ]}
            ]}
        """.trimIndent())
        val provider = SpotifyExportProvider()
        val playlists = provider.listPlaylists(ProviderInput.ExportFile(json))
        assertEquals(listOf("One", "Two"), playlists.map { it.name })
        assertEquals(listOf(1, 2), playlists.map { it.trackCount })
        val tracks = provider.readTracks(playlists[1]).toList()
        assertEquals(listOf("Second", "Local"), tracks.map { it.title })
        assertEquals("https://open.spotify.com/track/def", tracks[0].pageUrl)
        assertNull(tracks[1].pageUrl)
        assertNull(tracks[0].durationMs)
    }

    @Test fun spotifyYourLibraryUsesItsOwnShape() = runBlocking {
        val json = file("YourLibrary.json", """
            {"tracks":[{"artist":"Artist","album":"Album","track":"Liked song","uri":"spotify:track:xyz"}]}
        """.trimIndent())
        val (playlists, tracks) = read(SpotifyExportProvider(), json)
        assertEquals("Your Library", playlists.single().name)
        assertEquals("Liked song", tracks.single().title)
        assertEquals("https://open.spotify.com/track/xyz", tracks.single().pageUrl)
    }

    @Test fun spotifyZipReadsPlaylistAndLibraryWithoutExtracting() = runBlocking {
        val zip = tmp.newFile("spotify.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            fun add(name: String, text: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            add("Spotify Account Data/Playlist1.json", """{"playlists":[{"name":"Mix","items":[{"track":{"trackName":"One","artistName":"A","albumName":"B","trackUri":"spotify:track:one"}}]}]}""")
            add("Spotify Account Data/YourLibrary.json", """{"tracks":[{"artist":"A","album":"B","track":"Two","uri":"spotify:track:two"}]}""")
            add("Spotify Account Data/Identity.json", """{"ignored":true}""")
        }
        val provider = SpotifyExportProvider()
        val playlists = provider.listPlaylists(ProviderInput.ExportFile(zip))
        assertEquals(listOf("Mix", "Your Library"), playlists.map { it.name })
        assertEquals("Two", provider.readTracks(playlists[1]).toList().single().title)
        assertTrue(zip.isFile)
    }
}
