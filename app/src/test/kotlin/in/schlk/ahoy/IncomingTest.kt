package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Test

class IncomingTest {
    @Test fun sharedNamesCannotEscapeIncoming() {
        assertEquals("x.mp3", safeImportName("../../x.mp3", "audio"))
        assertEquals("x.mp3", safeImportName("..\\..\\x.mp3", "audio"))
        assertEquals("a_b.mp3", safeImportName("a:b.mp3", "audio"))
        assertEquals("audio", safeImportName("..", "audio"))
        assertEquals("audio", safeImportName(null, "audio"))
    }
}
