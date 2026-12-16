package `in`.schlk.ahoy.library

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import `in`.schlk.ahoy.library.DuplicateLabel.IDENTICAL
import `in`.schlk.ahoy.library.DuplicateLabel.LIKELY
import `in`.schlk.ahoy.library.DuplicateLabel.SIMILAR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuplicatesTest {
    @get:Rule val tmp = TemporaryFolder()

    private var n = 0
    private fun song(title: String, artist: String = "", seconds: Int = 200, sha: String = "sha${n++}") =
        Song("id${n++}", "f$n.mp3", 1, 0, sha, title, artist, "", seconds * 1000L, null, "mp3", 0)

    private class Case(val a: Song, val b: Song, val want: DuplicateLabel?)

    // TODO: grow to the spec's 200 labelled pairs (real library names) and retune DuplicateRules.
    private val labelled = listOf(
        Case(song("Song", sha = "x"), song("Other", sha = "x"), IDENTICAL),
        Case(song("Bohemian Rhapsody", "Queen"), song("bohemian rhapsody", "QUEEN", 201), LIKELY),
        Case(song("03 - Héroes", "Héroes del Silencio"), song("Heroes", "Heroes del Silencio"), LIKELY),
        Case(song("Get Lucky (feat. Pharrell Williams)", "Daft Punk"), song("Get Lucky", "Daft Punk"), LIKELY),
        Case(song("Wonderwall (Official Video)", "Oasis"), song("Wonderwall", "Oasis", 202), LIKELY),
        Case(song("Hurt [Lyrics] 320kbps", "Johnny Cash"), song("Hurt", "Johnny Cash"), LIKELY),
        Case(song("Hallelujah", "Jeff Buckley"), song("Halelujah", "Jeff Buckley"), LIKELY),
        Case(song("Creep (Live)", "Radiohead", 260), song("Creep", "Radiohead", 238), SIMILAR), // D2
        Case(song("Creep (Live)", "Radiohead"), song("Creep", "Radiohead"), SIMILAR), // D2, same length
        Case(song("Blue Monday (Remix)", "New Order"), song("Blue Monday", "New Order"), SIMILAR),
        Case(song("Yesterday", "The Beatles", 125), song("Yesterday", "The Beatles", 180), SIMILAR),
        Case(song("Untitled"), song("Untitled", "Someone"), SIMILAR),
        Case(song("Hallelujah", "Jeff Buckley"), song("Hallelujah", "Leonard Cohen"), null), // cover
        Case(song("Yellow", "Coldplay"), song("Yellow Submarine", "The Beatles"), null),
        Case(song("One", "U2"), song("Two", "U2"), null),
    )

    @Test fun labelledSet() {
        val wrong = labelled.filter { labelPair(it.a, it.b) != it.want }
            .map { "${it.a.title} / ${it.b.title}: got ${labelPair(it.a, it.b)}, want ${it.want}" }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun liveIsNeverLikely() { // D2, through the whole finder
        val pairs = findDuplicates(listOf(song("Creep (Live)", "Radiohead"), song("Creep", "Radiohead")))
        assertTrue(pairs.none { it.label == LIKELY })
    }

    @Test fun identicalFilesAndKeepBothSurvivesRescan() = runBlocking { // D1 + D3
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        val dir = tmp.newFolder("root")
        val root = object : LibraryRoot { override val dir = dir }
        val lib = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {})
        root.ensureDirs()
        java.io.File(root.songs, "a.mp3").writeText("same bytes")
        java.io.File(root.songs, "totally different.mp3").writeText("same bytes")
        lib.scan()
        val pair = lib.duplicates().single()
        assertEquals(IDENTICAL, pair.label)

        lib.keepBoth(pair.b.id, pair.a.id)
        lib.scan()
        assertTrue(lib.duplicates().isEmpty())
        db.close()
    }

    @Test fun keepOneMovesPlaylistEntriesThenTrashes() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        val dir = tmp.newFolder("root2")
        val root = object : LibraryRoot { override val dir = dir }
        val lib = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {})
        root.ensureDirs()
        java.io.File(root.songs, "a.mp3").writeText("x")
        java.io.File(root.songs, "b.mp3").writeText("x")
        lib.scan()
        val (a, b) = db.dao().liveSongs().sortedBy { it.fileName }
        val p = lib.createPlaylist("Mix")
        lib.addToPlaylist(p, listOf(b.id))
        lib.keepOne(keep = a.id, drop = b.id)
        assertEquals(listOf(a.id), db.dao().entries(p).map { it.songId })
        assertEquals(listOf("a.mp3"), db.dao().liveSongs().filter { it.state == SongState.PRESENT }.map { it.fileName })
        db.close()
    }

    @Test fun trackMatchPrefersIsrcAndHandlesUnknownDuration() {
        val wanted = WantedTrack("Different title", "Different artist", null, null, " usrc1  ")
        val byIsrc = song("Not the same", "Nobody").copy(isrc = "USRC1")
        assertEquals(Match.Status.MATCHED, matchTrack(wanted, listOf(byIsrc)).status)
        assertEquals(byIsrc.id, matchTrack(wanted, listOf(byIsrc)).song?.id)

        val exact = song("Heroes", "Heroes del Silencio")
        val noLength = WantedTrack("03 - Héroes", "Héroes del Silencio", null, null, null)
        val match = matchTrack(noLength, listOf(exact))
        assertEquals(Match.Status.MATCHED, match.status)
        assertEquals(exact.id, match.song?.id)
    }

    @Test fun trackMatchSeparatesUncertainAndMissing() {
        val candidate = song("Yesterday", "The Beatles", 125)
        val uncertain = WantedTrack("Yesterday", "The Beatles", null, 180_000, null)
        assertEquals(Match.Status.UNCERTAIN, matchTrack(uncertain, listOf(candidate)).status)
        assertEquals(Match.Status.MISSING, matchTrack(uncertain.copy(artist = "Someone Else"), listOf(candidate)).status)
        assertEquals(Match.Status.MISSING, matchTrack(uncertain.copy(durationMs = 125_000), listOf(candidate.copy(state = SongState.MISSING))).status)
    }

    @Test fun settlingScanWaitsForStableSize() = runBlocking { // C1: no half-copied file
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AhoyDb::class.java).build()
        val dir = tmp.newFolder("root3")
        val root = object : LibraryRoot { override val dir = dir }
        val lib = Library(db, root, readTags = { null }, writeTitle = { _, _ -> true }, onFilesChanged = {})
        root.ensureDirs()
        val f = java.io.File(root.songs, "copying.mp3").apply { writeText("half") }
        lib.scan(settle = true)
        assertTrue(db.dao().liveSongs().isEmpty())
        f.appendText(" and the rest")
        lib.scan(settle = true)
        assertTrue(db.dao().liveSongs().isEmpty())
        lib.scan(settle = true)
        assertEquals(1, db.dao().liveSongs().size)
        db.close()
    }
}
