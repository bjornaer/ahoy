package `in`.schlk.ahoy.importer.free

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FreeSourcesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun internetArchiveParsesItemsAndSupportedFiles() = runBlocking {
        val source = InternetArchiveSource { url ->
            if ("advancedsearch" in url) {
                """{"response":{"docs":[{"identifier":"show-1","title":"Live show","creator":["Artist","Guest"],"licenseurl":"https://creativecommons.org/licenses/by-nc/4.0/","collection":["etree","audio"]}]}}"""
            } else {
                """{"files":[
                  {"name":"01 Intro.mp3","format":"MP3","size":"10"},
                  {"name":"01 Intro.mp3","format":"VBR MP3","size":"1000","sha1":"abc","length":"0:20"},
                  {"name":"02 Song.ogg","format":"Ogg Vorbis","size":"2000","sha1":"def","length":"1:02.5"},
                  {"name":"03 Finale.flac","format":"Flac","size":"3000","length":"62"},
                  {"name":"notes.txt","format":"Text","size":"1"}
                ]}"""
            }
        }
        val track = source.search("artist", 1).single()
        assertEquals("Live show", track.title)
        assertEquals("Artist, Guest", track.artist)
        assertEquals("Live Music Archive: non-commercial use only.", track.termsNote)
        val files = source.files(track)
        assertEquals(listOf(AudioFormat.MP3, AudioFormat.OGG, AudioFormat.FLAC), files.map { it.format })
        assertEquals("abc", files[0].sha1)
        assertEquals(20_000L, files[0].durationMs)
        assertEquals(62_500L, files[1].durationMs)
        assertEquals(62_000L, files[2].durationMs)
        assertEquals("https://archive.org/download/show-1/01%20Intro.mp3", files[0].url)
        assertEquals(listOf(1, 2, 3), files.map { it.trackNumber })
    }

    @Test fun jamendoRespectsDownloadFlagAndCachesPerPage() = runBlocking {
        var calls = 0
        val source = JamendoSource(
            clientId = { "client" },
            cacheDir = tmp.newFolder("cache"),
            now = { 1_000_000 },
            fetch = { url ->
                calls++
                assertTrue("offset=0" in url || "offset=20" in url)
                """{"results":[
                  {"id":"1","name":"Allowed","artist_name":"A","album_name":"B","duration":20,"shareurl":"https://jamendo.com/track/1","license_ccurl":"https://creativecommons.org/licenses/by/4.0/","audiodownload":"https://prod.jamendo.com/download/1","audiodownload_allowed":true,"audio":"https://prod.jamendo.com/stream/1"},
                  {"id":"2","name":"Preview only","artist_name":"C","duration":30,"audiodownload":"https://prod.jamendo.com/download/2","audiodownload_allowed":false,"audio":"https://prod.jamendo.com/stream/2"}
                ]}"""
            },
        )
        val tracks = source.search("song", 1)
        assertTrue(tracks[0].downloadable)
        assertFalse(tracks[1].downloadable)
        assertTrue(source.files(tracks[0]).isNotEmpty())
        assertTrue(source.files(tracks[1]).isEmpty())
        assertEquals("https://prod.jamendo.com/stream/2", tracks[1].previewUrl)
        source.search("song", 1)
        assertEquals(1, calls)
        source.search("song", 2)
        assertEquals(2, calls)
    }

    @Test fun combinedSearchKeepsResultsWhenOneSourceFails() = runBlocking {
        val good = object : FreeMusicSource {
            override val id = SourceId.INTERNET_ARCHIVE
            override suspend fun search(query: String, page: Int) = listOf(FreeTrack(
                remoteId = "ok", source = id, title = "Song", artist = "Artist", album = null,
                durationMs = null, pageUrl = "https://archive.org/details/ok", licenceUrl = null,
                termsNote = null, downloadable = true,
            ))
            override suspend fun files(track: FreeTrack) = emptyList<FreeFile>()
        }
        val bad = object : FreeMusicSource {
            override val id = SourceId.JAMENDO
            override suspend fun search(query: String, page: Int): List<FreeTrack> = throw IOException("down")
            override suspend fun files(track: FreeTrack) = emptyList<FreeFile>()
        }
        val result = searchFreeMusic(listOf(good, bad), "song", 1)
        assertEquals(listOf("ok"), result.tracks.map { it.remoteId })
        assertEquals("down", result.errors[SourceId.JAMENDO])
        assertNull(result.errors[SourceId.INTERNET_ARCHIVE])
    }
}
