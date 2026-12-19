package `in`.schlk.ahoy.library

import android.content.Context
import android.media.MediaScannerConnection
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class LibraryException(val problem: Problem) : Exception(problem.name) {
    enum class Problem { EMPTY_NAME, BAD_CHARACTERS, NAME_TOO_LONG, NAME_TAKEN, NOT_FOUND, FILE_OPERATION_FAILED }
}

data class Provenance(
    val source: String?,
    val sourceUrl: String?,
    val licenceUrl: String?,
    val credit: String?,
)

/**
 * Owns Songs/, .trash/ and the database. Every file change goes through here.
 *
 * File first, database second, tied together by a journal row (see [journalled]), so a
 * crash in between is completed or rolled back by [recover].
 */
class Library(
    private val db: AhoyDb,
    val root: LibraryRoot,
    private val readTags: (File) -> Tags?,
    private val writeTitle: (File, String) -> Boolean,
    /** Tells MediaStore about changed paths, or the PC sees ghosts over USB (step 1 finding). */
    private val onFilesChanged: (List<File>) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.dao()

    // ponytail: one lock for every file+db operation; per-song locks only if a profile ever asks.
    private val lock = Mutex()

    /** Sizes of new files seen by the last settling scan. */
    private val settling = HashMap<String, Long>()

    val songs = dao.songs()
    val trashed = dao.trashed()
    val playlists = dao.playlistSummaries()
    val downloads = dao.downloads()

    // The download worker writes progress every second, which re-runs every query on download_job.
    // These two only change when a job changes state, so distinctUntilChanged spares their screens a redraw a second.
    val activeDownloadCount = dao.activeDownloadCount().distinctUntilChanged()
    fun entryDownloadStates(playlistId: String) = dao.entryDownloadStates(playlistId).distinctUntilChanged()

    fun entries(playlistId: String) = dao.entriesWithSongs(playlistId)

    suspend fun entriesNow(playlistId: String) = dao.entries(playlistId)
    suspend fun downloadJob(id: String) = dao.downloadJob(id)

    /** The present song an earlier finished download of this Spotify/YouTube track produced, if any. */
    suspend fun downloadedSong(remoteId: String) = dao.downloadedSong(remoteId)

    suspend fun setSongRemoteId(songId: String, remoteId: String) = dao.setSongRemoteId(songId, remoteId)
    suspend fun upsert(job: DownloadJob) = dao.upsert(job)
    suspend fun pendingDownloads() = dao.pendingDownloads()
    suspend fun requeueRunningDownloads() = dao.requeueRunningDownloads()
    /** Moves the oldest [count] jobs held back for a later batch ([DOWNLOAD_WAITING]) into the queue; returns how many. */
    suspend fun releaseWaitingDownloads(count: Int) = dao.releaseWaitingDownloads(count)
    suspend fun waitingDownloadCount() = dao.waitingDownloadCount()
    /** Stop everything waiting: the jobs stay listed as failed with [DOWNLOAD_CANCELLED], so Retry brings them back. */
    suspend fun cancelPendingDownloads() = dao.failPendingDownloads(DOWNLOAD_CANCELLED)
    suspend fun setDownloadProgress(id: String, done: Long, total: Long?) = dao.setDownloadProgress(id, done, total)
    /** A cancelled or failed job keeps its partial file for Retry to resume; removing the job removes that too. */
    suspend fun deleteDownload(id: String) {
        if (dao.deleteDownload(id) > 0) File(root.incoming, "$id.part").delete()
    }
    suspend fun clearFinishedDownloads() = dao.clearFinishedDownloads()
    suspend fun songByFileName(name: String) = dao.songByName(name)

    suspend fun playlistNamesUsing(songId: String) = dao.playlistNamesUsing(songId)

    /** Songs in the order of [ids], skipping unknown and trashed ones. */
    suspend fun songs(ids: List<String>): List<Song> {
        // chunked: SQLite caps bound parameters per statement
        val byId = ids.distinct().chunked(500).flatMap { dao.songsByIds(it) }.associateBy { it.id }
        return ids.mapNotNull { id -> byId[id]?.takeIf { it.state != SongState.TRASHED } }
    }

    /** Where the song's file is right now. Lets the player follow renames and deletes mid-queue. */
    suspend fun fileOf(songId: String): File? = dao.song(songId)?.let {
        File(if (it.state == SongState.TRASHED) root.trash else root.songs, it.fileName)
    }

    /** Moves a validated audio file out of .incoming; every other importer goes through here. */
    suspend fun ingest(file: File, provenance: Provenance?): Song = locked {
        root.ensureDirs()
        val incoming = root.incoming.canonicalFile
        val source = file.canonicalFile
        val inside = source != incoming && source.toPath().startsWith(incoming.toPath())
        if (!inside || !source.isFile || !isAudio(source)) {
            if (inside) source.delete()
            fail(LibraryException.Problem.FILE_OPERATION_FAILED)
        }
        val tags = try { readTags(source) } catch (_: Exception) { null }
        // TagLib hands back an empty tag set, not null, for any file named .mp3, so a renamed .exe got through
        // (found with the Wi-Fi page). Only a real duration counts as TagLib recognising audio.
        if ((tags == null || tags.durationMs <= 0) && !hasAudioSignature(source)) {
            source.delete()
            fail(LibraryException.Problem.FILE_OPERATION_FAILED)
        }
        val to = try {
            checkName(source.nameWithoutExtension, source.name)
            uniqueName(source.name).also { checkName(it.removeSuffix(extensionOf(it)), it) }
        } catch (e: LibraryException) {
            source.delete()
            throw e
        }
        val id = newId()
        val row = Journal(
            id = newId(), kind = JournalKind.INGEST, songId = id,
            fromName = source.relativeTo(incoming).path, toName = to,
            createdAt = now(), provenance = encodeProvenance(provenance),
        )
        journalled(row) { source.renameTo(File(root.songs, to)) }
        dao.song(id) ?: fail(LibraryException.Problem.FILE_OPERATION_FAILED)
    }

    /** Startup work: finish or undo interrupted operations, empty old trash, scan. */
    suspend fun refresh() {
        recover()
        purgeExpiredTrash()
        scan()
    }

    // --- Duplicates (rules in Duplicates.kt). The user decides; nothing is deleted here by itself. ---

    /** Pairs to review, minus those marked Keep both. "Decide later" stores nothing, so the pair comes back. */
    suspend fun duplicates(): List<DuplicatePair> = withContext(Dispatchers.Default) {
        val keptBoth = dao.decisions().mapTo(HashSet()) { it.songA to it.songB }
        findDuplicates(dao.liveSongs().filter { it.state == SongState.PRESENT })
            .filter { pairKey(it.a.id, it.b.id) !in keptBoth }
    }

    suspend fun keepBoth(a: String, b: String) {
        val (x, y) = pairKey(a, b)
        dao.insert(DuplicateDecision(x, y, KEEP_BOTH, now()))
    }

    /** Playlist entries move to [keep] first, then [drop] goes to the trash (undo from Trash). */
    suspend fun keepOne(keep: String, drop: String) {
        locked { dao.moveEntries(drop, keep) }
        trash(drop)
    }

    private fun pairKey(a: String, b: String) = if (a < b) a to b else b to a

    /** Renames the file (extension kept) and, if asked, the title tag. */
    suspend fun rename(songId: String, newName: String, alsoTitle: Boolean) = locked {
        val song = dao.song(songId)?.takeIf { it.state != SongState.TRASHED } ?: fail(LibraryException.Problem.NOT_FOUND)
        val base = newName.trim()
        val to = base + extensionOf(song.fileName)
        checkName(base, to)
        if (to != song.fileName) {
            val caseOnly = to.equals(song.fileName, ignoreCase = true)
            if (!caseOnly && (dao.songByName(to) != null || File(root.songs, to).exists())) fail(LibraryException.Problem.NAME_TAKEN)
            journalled(Journal(newId(), JournalKind.RENAME, song.id, song.fileName, to, now())) {
                File(root.songs, song.fileName).renameTo(File(root.songs, to))
            }
        }
        val file = File(root.songs, to)
        // A crash after the rename but before this update is fine: the next scan sees size/mtime change and rereads.
        if (alsoTitle && writeTitle(file, base)) {
            dao.update(dao.song(songId)!!.copy(title = base, size = file.length(), mtime = file.lastModified(), sha256 = sha256(file)))
        }
        syncPlaylistFiles()
    }

    /** Best-effort metadata enrichment never changes the audio file or provenance. */
    suspend fun updateSongMetadata(songId: String, title: String, artist: String, album: String) = locked {
        val song = dao.song(songId) ?: fail(LibraryException.Problem.NOT_FOUND)
        dao.update(song.copy(
            title = title.ifBlank { song.title },
            artist = artist.ifBlank { song.artist },
            album = album.ifBlank { song.album },
        ))
        syncPlaylistFiles()
    }

    /** Sets exactly these values, blanks included: how an edit from the metadata picker is undone. */
    suspend fun setSongMetadata(songId: String, title: String, artist: String, album: String) = locked {
        val song = dao.song(songId) ?: fail(LibraryException.Problem.NOT_FOUND)
        dao.update(song.copy(title = title, artist = artist, album = album))
        syncPlaylistFiles()
    }

    /** Moves the file to .trash/<id>.<ext>; [restore] undoes it for 30 days. */
    suspend fun trash(songId: String) = locked {
        val song = dao.song(songId)?.takeIf { it.state != SongState.TRASHED } ?: fail(LibraryException.Problem.NOT_FOUND)
        val to = song.id + extensionOf(song.fileName)
        journalled(Journal(newId(), JournalKind.TRASH, song.id, song.fileName, to, now())) {
            val src = File(root.songs, song.fileName)
            !src.exists() || src.renameTo(File(root.trash, to)) // a missing song has no file to move
        }
        syncPlaylistFiles()
    }

    /** Back into Songs/ under its old name, or "name (2).ext" if that is taken now. */
    suspend fun restore(songId: String) = locked {
        val song = dao.song(songId)?.takeIf { it.state == SongState.TRASHED } ?: fail(LibraryException.Problem.NOT_FOUND)
        val to = uniqueName(song.trashedName ?: song.fileName)
        journalled(Journal(newId(), JournalKind.RESTORE, song.id, song.fileName, to, now())) {
            val src = File(root.trash, song.fileName)
            !src.exists() || src.renameTo(File(root.songs, to)) // no file: next scan marks it missing
        }
        syncPlaylistFiles()
    }

    /** Deletes trashed songs for good once they're older than [keepMs]; 0 empties the trash. */
    suspend fun purgeExpiredTrash(keepMs: Long = TRASH_KEEP_MS) = locked {
        for (song in dao.trashedBefore(now() - keepMs + 1)) {
            journalled(Journal(newId(), JournalKind.PURGE, song.id, song.fileName, null, now())) {
                val f = File(root.trash, song.fileName)
                !f.exists() || f.delete()
            }
        }
        syncPlaylistFiles()
    }

    /**
     * For each journal row left by a crash: file op done -> apply its db change; not done -> drop the row.
     * Same [applyDb] as the normal path, so both end in the same state.
     */
    suspend fun recover() = locked {
        for (row in dao.journal()) {
            // A case-only rename looks "not done" on case-insensitive storage; db keeps the old case, NOCASE lookups still match.
            val done = !source(row).exists() && target(row)?.exists() != false
            if (done) db.withTransaction { applyDb(row); dao.deleteJournal(row.id) } else dao.deleteJournal(row.id)
        }
    }

    /** Spec scanning rules. Returns nothing; Room flows update the UI. */
    /**
     * [settle]: skip a new file until it has the same size on two scans in a row, so a song still
     * being copied over USB is not added half-written (test C1). The import screen scans like this.
     */
    suspend fun scan(settle: Boolean = false) = locked {
        val changed = root.ensureDirs().toMutableList()

        // Audio dropped in the root or a subfolder moves into Songs/.
        val skip = setOf(root.songs, root.playlists, root.incoming, root.trash)
        val strays = root.dir.walkTopDown().onEnter { it !in skip }.filter { it.isFile && isAudio(it) }.toList()
        for (f in strays) {
            val to = File(root.songs, uniqueName(f.name))
            if (f.renameTo(to)) changed += listOf(f, to)
        }

        val files = root.songs.listFiles().orEmpty().filter { it.isFile && isAudio(it) }
        val known = dao.liveSongs()
        val byName = known.associateBy { it.fileName.lowercase() }
        val names = files.mapTo(HashSet()) { it.name.lowercase() }
        val orphans = known.filter { it.fileName.lowercase() !in names }.toMutableList()

        for (f in files) {
            val song = byName[f.name.lowercase()]
            when {
                song == null && settle && settling.put(f.name, f.length()) != f.length() -> Unit
                song == null -> {
                    val sha = sha256(f)
                    // Same bytes as a song whose file is gone: renamed on the PC, keep the id (and playlists).
                    val moved = orphans.firstOrNull { it.sha256 == sha }
                    if (moved != null) {
                        orphans -= moved
                        dao.update(moved.copy(fileName = f.name, size = f.length(), mtime = f.lastModified(), state = SongState.PRESENT))
                    } else {
                        dao.insert(describe(f, null, sha))
                    }
                }
                song.size != f.length() || song.mtime != f.lastModified() -> {
                    val sha = sha256(f)
                    // Same bytes, new date (copied to another phone): keep the details the user may have edited.
                    dao.update(
                        if (sha == song.sha256) song.copy(fileName = f.name, size = f.length(), mtime = f.lastModified(), state = SongState.PRESENT)
                        else describe(f, song, sha),
                    )
                }
                song.state != SongState.PRESENT || song.fileName != f.name ->
                    dao.update(song.copy(state = SongState.PRESENT, fileName = f.name))
            }
        }
        for (gone in orphans) if (gone.state != SongState.MISSING) dao.update(gone.copy(state = SongState.MISSING))

        if (dao.deleteExpiredEntries(now()) > 0) dao.renumberEntries()
        val present = dao.liveSongs().filter { it.state == SongState.PRESENT }
        for (entry in dao.wantedEntries()) {
            val want = WantedTrack(
                title = entry.wantedTitle!!, artist = entry.wantedArtist.orEmpty(),
                album = entry.wantedAlbum, durationMs = entry.wantedDurationMs, isrc = entry.wantedIsrc,
                source = entry.wantedSource, remoteId = entry.wantedRemoteId, pageUrl = entry.wantedPageUrl,
            )
            val match = matchTrack(want, present)
            if (match.status == Match.Status.MATCHED && match.song != null) dao.setEntrySong(entry.id, match.song.id)
        }

        if (changed.isNotEmpty()) onFilesChanged(changed)
        syncPlaylistFiles()
    }

    // --- Backup and restore. Only the database: audio files stay where they are. ---

    /** A consistent copy of the database in one new file, safe while the app is in use. */
    suspend fun snapshotTo(file: File) = locked {
        file.delete() // VACUUM INTO refuses an existing file
        db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(file.path))
    }

    /**
     * Replaces songs, playlists and duplicate decisions with those in [backup], all or nothing. Downloads are dropped:
     * old queued ones must not start by themselves. Call [refresh] afterwards to match the rows with the files here.
     */
    suspend fun replaceWith(backup: AhoyDb, beforeReplacing: suspend () -> Unit = {}) {
        val from = backup.dao()
        val songs = from.allSongs()
        val lists = from.allPlaylists()
        // These become file names. The backup is a file from outside, so nothing in it may point out of our folders.
        if (songs.any { !isPlainName(it.id) || !isPlainName(it.fileName) }) fail(LibraryException.Problem.BAD_CHARACTERS)
        lists.forEach { checkName(it.name, "${it.name}.m3u8") }
        val entries = from.allEntries()
        val decisions = from.decisions()
        beforeReplacing()
        locked {
            val oldLists = dao.allPlaylists()
            db.withTransaction {
                dao.clearJournal()
                dao.clearDownloads()
                dao.clearDecisions()
                dao.clearEntries()
                dao.clearPlaylists()
                dao.clearSongs()
                songs.forEach { dao.insert(it) }
                lists.forEach { dao.insert(it) }
                entries.forEach { dao.insert(it) }
                decisions.forEach { dao.insert(it) }
            }
            val gone = oldLists.filter { old -> lists.none { it.name.equals(old.name, ignoreCase = true) } }.map { playlistFile(it.name) }
            gone.forEach { it.delete() }
            // Trashed since the backup, which still lists them as songs: their files come back.
            val returned = songs.filter { it.state != SongState.TRASHED }.mapNotNull { song ->
                val trashed = File(root.trash, song.id + extensionOf(song.fileName))
                val file = File(root.songs, song.fileName)
                file.takeIf { trashed.isFile && !it.exists() && trashed.renameTo(it) }
            }
            if (gone.isNotEmpty() || returned.isNotEmpty()) onFilesChanged(gone + returned)
        }
    }

    // --- Playlists. The database is the truth; Playlists/<name>.m3u8 is a copy for the PC. ---

    suspend fun createPlaylist(name: String): String = locked {
        val n = checkedPlaylistName(name)
        if (dao.playlistByName(n) != null) fail(LibraryException.Problem.NAME_TAKEN)
        val id = newId()
        dao.insert(Playlist(id, n, now(), now()))
        writePlaylistFile(id)
        id
    }

    suspend fun renamePlaylist(playlistId: String, name: String) = locked {
        val playlist = dao.playlist(playlistId) ?: fail(LibraryException.Problem.NOT_FOUND)
        val n = checkedPlaylistName(name)
        if (n == playlist.name) return@locked
        val other = dao.playlistByName(n)
        if (other != null && other.id != playlistId) fail(LibraryException.Problem.NAME_TAKEN)
        dao.update(playlist.copy(name = n, updatedAt = now()))
        val old = playlistFile(playlist.name)
        old.delete() // before writing: a case-only rename is the same file on this storage
        onFilesChanged(listOf(old))
        writePlaylistFile(playlistId)
    }

    /** Removes the playlist, its entries (FK cascade) and its .m3u8. Songs stay. */
    suspend fun deletePlaylist(playlistId: String) = locked {
        val playlist = dao.playlist(playlistId) ?: return@locked
        dao.deletePlaylist(playlistId)
        val file = playlistFile(playlist.name)
        file.delete()
        onFilesChanged(listOf(file))
    }

    /** Appends; a song can be in a playlist more than once. */
    suspend fun addToPlaylist(playlistId: String, songIds: List<String>) = locked {
        val playlist = dao.playlist(playlistId) ?: fail(LibraryException.Problem.NOT_FOUND)
        db.withTransaction {
            var position = dao.entryCount(playlistId)
            for (songId in songIds) dao.insert(PlaylistEntry(newId(), playlistId, position++, songId))
            dao.update(playlist.copy(updatedAt = now()))
        }
        writePlaylistFile(playlistId)
    }

    /** Imports remote order and metadata; a null song id leaves a wanted, missing entry. */
    suspend fun importPlaylist(
        name: String,
        tracks: List<Pair<WantedTrack, String?>>,
        mergeInto: String?,
    ): String = locked {
        val existing = mergeInto?.let { dao.playlist(it) ?: fail(LibraryException.Problem.NOT_FOUND) }
        val playlistName = if (existing == null) checkedPlaylistName(name) else existing.name
        if (existing == null && dao.playlistByName(playlistName) != null) fail(LibraryException.Problem.NAME_TAKEN)
        val id = existing?.id ?: newId()
        val timestamp = now()
        db.withTransaction {
            if (existing == null) dao.insert(Playlist(id, playlistName, timestamp, timestamp, source = tracks.firstOrNull()?.first?.source))
            var position = dao.entryCount(id)
            for ((want, songId) in tracks) {
                if (songId != null && dao.song(songId)?.state != SongState.PRESENT) fail(LibraryException.Problem.NOT_FOUND)
                dao.insert(PlaylistEntry(
                    id = newId(), playlistId = id, position = position++, songId = songId,
                    wantedTitle = want.title, wantedArtist = want.artist, wantedAlbum = want.album,
                    wantedDurationMs = want.durationMs, wantedIsrc = want.isrc,
                    wantedSource = want.source, wantedRemoteId = want.remoteId, wantedPageUrl = want.pageUrl,
                    expiresAt = if (want.source == "YOUTUBE" && songId == null) timestamp + YOUTUBE_WANTED_KEEP_MS else null,
                ))
            }
            dao.playlist(id)?.let { dao.update(it.copy(updatedAt = timestamp)) }
        }
        syncPlaylistFiles()
        id
    }

    /** Links a wanted entry to a file the user or a download has just supplied. */
    suspend fun assignSong(entryId: String, songId: String) = locked {
        val entry = dao.entry(entryId) ?: fail(LibraryException.Problem.NOT_FOUND)
        if (dao.song(songId)?.state != SongState.PRESENT) fail(LibraryException.Problem.NOT_FOUND)
        db.withTransaction {
            dao.setEntrySong(entryId, songId)
            dao.playlist(entry.playlistId)?.let { dao.update(it.copy(updatedAt = now())) }
        }
        writePlaylistFile(entry.playlistId)
    }

    suspend fun removeEntries(playlistId: String, entryIds: List<String>) = locked {
        db.withTransaction {
            dao.deleteEntries(entryIds)
            dao.renumberEntries()
            dao.playlist(playlistId)?.let { dao.update(it.copy(updatedAt = now())) }
        }
        writePlaylistFile(playlistId)
    }

    /** Undo for [removeEntries]: puts [entry] back at its old position, unless its playlist is gone. */
    suspend fun restoreEntry(entry: PlaylistEntry) = locked {
        val restored = db.withTransaction {
            if (dao.playlist(entry.playlistId) == null || dao.entry(entry.id) != null) return@withTransaction false
            val current = dao.entries(entry.playlistId).map { it.id }
            // A song trashed meanwhile leaves the entry wanted (missing), as a removal of the song would have.
            val songId = entry.songId?.takeIf { dao.song(it)?.state == SongState.PRESENT }
            dao.insert(entry.copy(songId = songId, position = current.size))
            val order = current.toMutableList().apply { add(entry.position.coerceIn(0, size), entry.id) }
            order.forEachIndexed { index, id -> dao.setPosition(id, index) }
            dao.playlist(entry.playlistId)?.let { dao.update(it.copy(updatedAt = now())) }
            true
        }
        if (restored) writePlaylistFile(entry.playlistId)
    }

    /** [entryIds] in their new order, as the UI shows them after a drag. Rewritten in one transaction. */
    suspend fun reorder(playlistId: String, entryIds: List<String>) = locked {
        db.withTransaction {
            val current = dao.entries(playlistId)
            // Ignore a stale order (entries added or removed meanwhile) rather than corrupting positions.
            if (current.map { it.id }.toSet() != entryIds.toSet() || current.size != entryIds.size) return@withTransaction
            val position = current.associate { it.id to it.position }
            entryIds.forEachIndexed { index, id -> if (position[id] != index) dao.setPosition(id, index) }
            dao.playlist(playlistId)?.let { dao.update(it.copy(updatedAt = now())) }
        }
        writePlaylistFile(playlistId)
    }

    /** Settings > Rebuild playlists (A4): every .m3u8 written again from the database. */
    suspend fun rebuildPlaylistFiles() = locked {
        root.ensureDirs()
        syncPlaylistFiles()
    }

    private fun playlistFile(name: String) = File(root.playlists, "$name.m3u8")

    /**
     * A valid, unused playlist name close to [raw], for names Ahoy makes up itself (an album's title,
     * a remote playlist's name): "Sermon: Easter" becomes "Sermon - Easter", a taken one gets " (2)".
     */
    suspend fun suggestPlaylistName(raw: String): String {
        var base = raw.replace(":", " -").replace('/', '-').replace('\\', '-')
            .filter { it !in BAD_CHARACTERS && it >= ' ' }.replace(Regex("\\s+"), " ").trim()
        while ("$base (99).m3u8".toByteArray(Charsets.UTF_8).size > 200) base = base.dropLast(1).trimEnd()
        if (base.isEmpty()) base = "Playlist"
        var candidate = base
        var n = 1
        while (dao.playlistByName(candidate) != null) candidate = "$base (${++n})"
        return candidate
    }

    private fun checkedPlaylistName(name: String): String {
        val n = name.trim()
        checkName(n, "$n.m3u8") // the name is also a file name
        return n
    }

    private suspend fun syncPlaylistFiles() {
        for (playlist in dao.allPlaylists()) writePlaylistFile(playlist.id)
    }

    /** Writes only when the text changed, so a sync after every library change stays cheap. */
    private suspend fun writePlaylistFile(playlistId: String) {
        val playlist = dao.playlist(playlistId) ?: return
        val text = buildString {
            append("#EXTM3U\n")
            for ((entry, song) in dao.entriesWithSongsNow(playlistId)) {
                val artist = song?.artist ?: entry.wantedArtist
                val title = song?.title ?: entry.wantedTitle
                val label = listOfNotNull(artist, title).filter { it.isNotEmpty() }.joinToString(" - ").replace('\n', ' ')
                if (song == null || song.state != SongState.PRESENT) {
                    append("# missing: ").append(label).append('\n')
                } else {
                    append("#EXTINF:").append(song.durationMs / 1000).append(',').append(label).append('\n')
                    append("../Songs/").append(song.fileName).append('\n')
                }
            }
        }
        val file = playlistFile(playlist.name)
        if (file.isFile && file.readText() == text) return
        file.parentFile?.mkdirs()
        file.writeText(text)
        onFilesChanged(listOf(file))
    }

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    /** 1) journal row  2) file op  3) db change + journal delete in one transaction. */
    private suspend fun journalled(row: Journal, fileOp: () -> Boolean) {
        dao.insert(row)
        if (!fileOp()) {
            dao.deleteJournal(row.id)
            fail(LibraryException.Problem.FILE_OPERATION_FAILED)
        }
        db.withTransaction {
            applyDb(row)
            dao.deleteJournal(row.id)
        }
        onFilesChanged(listOfNotNull(source(row), target(row)))
    }

    private suspend fun applyDb(row: Journal) {
        when (row.kind) {
            JournalKind.RENAME -> dao.setFileName(row.songId, row.toName!!)
            JournalKind.TRASH -> dao.markTrashed(row.songId, row.fromName, row.toName!!, row.createdAt)
            JournalKind.RESTORE -> dao.markRestored(row.songId, row.toName!!)
            JournalKind.PURGE -> {
                dao.deleteSong(row.songId) // FK sets entries' song_id to NULL
                dao.deleteEmptyEntries()
                dao.renumberEntries()
            }
            JournalKind.INGEST -> if (dao.song(row.songId) == null) {
                val file = File(root.songs, row.toName!!)
                val provenance = decodeProvenance(row.provenance)
                val song = describe(file, null, sha256(file)).copy(
                    id = row.songId, addedAt = row.createdAt,
                    source = provenance?.source, sourceUrl = provenance?.sourceUrl,
                    licenceUrl = provenance?.licenceUrl, credit = provenance?.credit,
                )
                dao.insert(song)
            }
        }
    }

    private fun source(row: Journal) = when (row.kind) {
        JournalKind.RENAME, JournalKind.TRASH -> File(root.songs, row.fromName)
        JournalKind.INGEST -> File(root.incoming, row.fromName)
        else -> File(root.trash, row.fromName)
    }

    private fun target(row: Journal) = when (row.kind) {
        JournalKind.RENAME, JournalKind.RESTORE, JournalKind.INGEST -> File(root.songs, row.toName!!)
        JournalKind.TRASH -> File(root.trash, row.toName!!)
        else -> null
    }

    private suspend fun uniqueName(name: String): String {
        val ext = extensionOf(name)
        val base = name.removeSuffix(ext)
        var candidate = name
        var n = 1
        while (File(root.songs, candidate).exists() || dao.songByName(candidate) != null) candidate = "$base (${++n})$ext"
        return candidate
    }

    private fun describe(f: File, old: Song?, sha: String): Song {
        val tags = readTags(f)
        val fresh = Song(
            id = old?.id ?: newId(),
            fileName = f.name,
            size = f.length(),
            mtime = f.lastModified(),
            sha256 = sha,
            title = tags?.title ?: f.nameWithoutExtension,
            artist = tags?.artist.orEmpty(),
            album = tags?.album.orEmpty(),
            durationMs = tags?.durationMs ?: 0,
            isrc = tags?.isrc,
            format = f.extension.lowercase(),
            addedAt = old?.addedAt ?: now(),
        )
        // Keep where it came from (downloads, step 7).
        return if (old == null) fresh else fresh.copy(source = old.source, sourceUrl = old.sourceUrl, licenceUrl = old.licenceUrl, credit = old.credit)
    }

    companion object {
        const val KEEP_BOTH = "keep_both"
        const val TRASH_KEEP_MS = 30L * 24 * 60 * 60 * 1000
        const val YOUTUBE_WANTED_KEEP_MS = 30L * 24 * 60 * 60 * 1000
        val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")

        @Volatile private var instance: Library? = null

        fun get(context: Context): Library = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context) = adoptHandoff(app).let { Library(
            db = AhoyDb.open(app, "ahoy.db"),
            root = MediaDirsRoot(app),
            readTags = ::readTags,
            writeTitle = ::writeTitle,
            onFilesChanged = { files -> MediaScannerConnection.scanFile(app, files.map { it.path }.toTypedArray(), null, null) },
        ) }

        /**
         * Moving from another Ahoy install (e.g. the debug build) to this one without root: adb copies the songs,
         * plus that app's database and covers into <media>/.handoff/, and the next start adopts them before Room
         * opens, then deletes the folder. Only apps with all-files access can write here, and they could replace
         * the songs themselves anyway. Covers live in the app's files/art (see CoverImage.coverFile).
         */
        private fun adoptHandoff(app: Context) {
            val handoff = File(app.externalMediaDirs.firstOrNull() ?: return, ".handoff")
            val db = File(handoff, "ahoy.db")
            if (!db.isFile) return
            val target = app.getDatabasePath("ahoy.db")
            target.parentFile?.mkdirs()
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File(target.path + suffix).delete()
            db.copyTo(target)
            File(handoff, "ahoy.db-wal").takeIf { it.isFile }?.copyTo(File(target.path + "-wal"))
            File(handoff, "art").takeIf { it.isDirectory }?.copyRecursively(File(app.filesDir, "art"), overwrite = true)
            handoff.deleteRecursively()
        }
    }
}

private fun hasAudioSignature(file: File): Boolean {
    val bytes = ByteArray(12)
    try {
        file.inputStream().use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val read = input.read(bytes, offset, bytes.size - offset)
                if (read <= 0) break
                offset += read
            }
        }
    } catch (_: Exception) {
        return false
    }
    fun ascii(at: Int, length: Int) = bytes.copyOfRange(at, at + length).toString(Charsets.US_ASCII)
    // 11 set sync bits: an MP3 frame without an ID3 tag, or AAC in ADTS.
    val frameSync = bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0
    return ascii(0, 3) == "ID3" || ascii(0, 4) == "fLaC" || ascii(0, 4) == "OggS" ||
        (ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE") || ascii(4, 4) == "ftyp" || frameSync
}

private fun encodeProvenance(provenance: Provenance?): String? = provenance?.let {
    JSONObject().apply {
        put("source", it.source)
        put("sourceUrl", it.sourceUrl)
        put("licenceUrl", it.licenceUrl)
        put("credit", it.credit)
    }.toString()
}

private fun decodeProvenance(json: String?): Provenance? {
    if (json == null) return null
    val value = JSONObject(json)
    fun text(name: String) = if (value.has(name) && !value.isNull(name)) value.getString(name) else null
    return Provenance(text("source"), text("sourceUrl"), text("licenceUrl"), text("credit"))
}

private fun fail(problem: LibraryException.Problem): Nothing = throw LibraryException(problem)

private fun newId() = UUID.randomUUID().toString()

/** ".mp3" or "" */
private fun extensionOf(name: String): String = name.lastIndexOf('.').let { if (it > 0) name.substring(it) else "" }

/** A file name with no path in it. */
private fun isPlainName(name: String) = name.isNotEmpty() && '/' !in name && '\u0000' !in name && name != "." && name != ".."

private fun isAudio(f: File) = f.extension.lowercase() in Library.AUDIO_EXTENSIONS

private val BAD_CHARACTERS = "/\\:*?\"<>|".toSet()

internal fun checkName(base: String, fullName: String) {
    if (base.isEmpty()) fail(LibraryException.Problem.EMPTY_NAME)
    if (base.any { it in BAD_CHARACTERS || it < ' ' }) fail(LibraryException.Problem.BAD_CHARACTERS)
    if (fullName.toByteArray(Charsets.UTF_8).size > 200) fail(LibraryException.Problem.NAME_TOO_LONG)
}

private fun sha256(f: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** The error a download job gets when the user cancels the queue. */
const val DOWNLOAD_CANCELLED = "cancelled"

/** [DownloadJob.state] of a song held back for a later batch; Library.releaseWaitingDownloads queues it. */
const val DOWNLOAD_WAITING = "waiting"
