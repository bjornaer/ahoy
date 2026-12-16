package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Test

class MetadataPickerTest {
    @Test
    fun choicesDropBlanksDuplicatesAndTheCurrentValue() {
        val found = listOf("Vienna", " The Stranger ", "", "the stranger", "Live at Shea", "52nd Street", "Glass Houses")
        assertEquals(listOf("The Stranger", "Live at Shea", "52nd Street"), fieldChoices("vienna", found))
    }
}
