package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    @Test
    fun releaseTagsCompareByNumberNotText() {
        assertEquals(1_001_000, versionCode("v1.1.0"))
        assertEquals(1_001_000, versionCode("1.1.0"))
        assertTrue(versionCode("v1.10.0")!! > versionCode("v1.9.9")!!)
        assertNull(versionCode("dev"))
        assertNull(versionCode("v1.1.0-beta.1")) // prereleases are never offered
    }

    @Test
    fun checksumComesFromTheSha256sumLine() {
        val hex = "a".repeat(64)
        assertEquals(hex, sha256From("$hex  ahoy-v1.1.0.apk\n"))
        assertNull(sha256From("<html>Not Found</html>"))
    }
}
