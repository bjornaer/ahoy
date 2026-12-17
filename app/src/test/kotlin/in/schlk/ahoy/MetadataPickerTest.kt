package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MetadataPickerTest {
    @Test
    fun choicesDropBlanksDuplicatesAndTheCurrentValue() {
        val found = listOf("Vienna", " The Stranger ", "", "the stranger", "Live at Shea", "52nd Street", "Glass Houses")
        assertEquals(listOf("The Stranger", "Live at Shea", "52nd Street"), fieldChoices("vienna", found))
    }

    @Test
    fun searchTitleDropsStreamingEditions() {
        mapOf(
            "Blackbird - Remastered 2009" to "Blackbird",
            "Wild Horses - 2009 Mix" to "Wild Horses",
            "Landslide (Live) [HD]" to "Landslide",
            "You Can't Always Get What You Want (Remastered 2019)" to "You Can't Always Get What You Want",
            "Vienna" to "Vienna",
            "Anti-Hero" to "Anti-Hero", // a hyphen in the name is not an edition
            "Live and Let Die" to "Live and Let Die", // nor is a version word outside a suffix
            "Smells Like Teen Spirit - Butch Vig Mix" to "Smells Like Teen Spirit",
        ).forEach { (raw, expected) -> assertEquals(raw, expected, searchTitle(raw)) }
    }

    @Test
    fun searchTitleCleansFileNames() {
        mapOf(
            "2021-01-03_6_Lully,_Lullay" to "Lully, Lullay",
            "2021-01-03_2_The_First_Nowell" to "The First Nowell",
            "06 - Vienna" to "Vienna",
            "06. Vienna" to "Vienna",
            "99 Luftballons" to "99 Luftballons",
            "1979" to "1979",
            "2019-05-12 Sermon - Set Apart" to "Sermon - Set Apart",
        ).forEach { (raw, expected) -> assertEquals(raw, expected, searchTitle(raw)) }
    }

    @Test
    fun officialStudioAlbumBeatsCompilationsAndLiveSets() {
        // Real MusicBrainz answer (trimmed) for Belinda Carlisle's "Heaven Is a Place on Earth": the studio
        // album is the sixth recording, behind a compilation, a bootleg DJ mix and two live albums.
        val raw = javaClass.getResource("/musicbrainz-heaven.json")!!.readText()
        assertEquals("Heaven on Earth", musicBrainzCandidates(raw, 1).single().album)
    }
}
