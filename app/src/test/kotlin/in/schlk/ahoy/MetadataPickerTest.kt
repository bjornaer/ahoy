package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
