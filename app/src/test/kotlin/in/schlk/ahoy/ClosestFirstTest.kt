package `in`.schlk.ahoy

import org.junit.Assert.assertEquals
import org.junit.Test

class ClosestFirstTest {
    @Test
    fun nearestLengthFirstUnknownLast() {
        val results = listOf("live" to 300_000L, "unknown" to null, "album" to 231_000L, "radio edit" to 200_000L)
        assertEquals(listOf("album", "radio edit", "live", "unknown"), closestFirst(results, 230_000L) { it.second }.map { it.first })
        assertEquals(results, closestFirst(results, null) { it.second }) // no wanted length: YouTube's order
    }
}
