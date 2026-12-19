package `in`.schlk.ahoy.library

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Room
import androidx.room.Transaction
import androidx.room.Embedded
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object SongState {
    const val PRESENT = "present"
    const val MISSING = "missing"
    const val TRASHED = "trashed"
}

// file_name NOCASE: shared storage is case-insensitive, so "A.mp3" and "a.mp3" are one file.
@Entity(tableName = "song", indices = [Index(value = ["file_name"], unique = true), Index("sha256"), Index("remote_id")])
data class Song(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "file_name", collate = ColumnInfo.NOCASE) val fileName: String,
    val size: Long,
    val mtime: Long,
    val sha256: String,
    val title: String,
    val artist: String,
    val album: String,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    val isrc: String? = null,
    val format: String,
    @ColumnInfo(name = "added_at") val addedAt: Long,
    val state: String = SongState.PRESENT,
    val source: String? = null,
    @ColumnInfo(name = "source_url") val sourceUrl: String? = null,
    @ColumnInfo(name = "licence_url") val licenceUrl: String? = null,
    val credit: String? = null,
    // Not in the spec's column list; needed for 30-day trash and restoring the old name.
    @ColumnInfo(name = "trashed_at") val trashedAt: Long? = null,
    @ColumnInfo(name = "trashed_name") val trashedName: String? = null,
    /** The Spotify/YouTube track this was downloaded for ("spotify:track:…", a video ID), so another playlist reuses it. */
    @ColumnInfo(name = "remote_id") val remoteId: String? = null,
)

@Entity(tableName = "playlist", indices = [Index(value = ["name"], unique = true)])
data class Playlist(
    @PrimaryKey val id: String,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    val source: String? = null,
    @ColumnInfo(name = "source_ref") val sourceRef: String? = null,
)

@Entity(
    tableName = "playlist_entry",
    foreignKeys = [
        ForeignKey(Playlist::class, ["id"], ["playlist_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Song::class, ["id"], ["song_id"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("playlist_id", "position"), Index("song_id")],
)
data class PlaylistEntry(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "playlist_id") val playlistId: String,
    val position: Int,
    @ColumnInfo(name = "song_id") val songId: String?,
    @ColumnInfo(name = "wanted_title") val wantedTitle: String? = null,
    @ColumnInfo(name = "wanted_artist") val wantedArtist: String? = null,
    @ColumnInfo(name = "wanted_album") val wantedAlbum: String? = null,
    @ColumnInfo(name = "wanted_duration_ms") val wantedDurationMs: Long? = null,
    @ColumnInfo(name = "wanted_isrc") val wantedIsrc: String? = null,
    @ColumnInfo(name = "wanted_source") val wantedSource: String? = null,
    @ColumnInfo(name = "wanted_remote_id") val wantedRemoteId: String? = null,
    @ColumnInfo(name = "wanted_page_url") val wantedPageUrl: String? = null,
    @ColumnInfo(name = "expires_at") val expiresAt: Long? = null,
)

/** song_a is always the smaller id, so a pair is stored once. */
@Entity(tableName = "duplicate_decision", primaryKeys = ["song_a", "song_b"])
data class DuplicateDecision(
    @ColumnInfo(name = "song_a") val songA: String,
    @ColumnInfo(name = "song_b") val songB: String,
    val decision: String,
    @ColumnInfo(name = "decided_at") val decidedAt: Long,
)

@Entity(tableName = "download_job", indices = [Index("entry_id"), Index("state")])
data class DownloadJob(
    @PrimaryKey val id: String,
    val source: String,
    val url: String,
    @ColumnInfo(name = "allowed_hosts") val allowedHosts: String,
    @ColumnInfo(name = "checksum_algorithm") val checksumAlgorithm: String? = null,
    @ColumnInfo(name = "checksum_hex") val checksumHex: String? = null,
    val format: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long? = null,
    @ColumnInfo(name = "page_url") val pageUrl: String? = null,
    @ColumnInfo(name = "licence_url") val licenceUrl: String? = null,
    val credit: String? = null,
    @ColumnInfo(name = "entry_id") val entryId: String? = null,
    val state: String = "queued",
    val error: String? = null,
    @ColumnInfo(name = "song_id") val songId: String? = null,
    @ColumnInfo(name = "bytes_done") val bytesDone: Long = 0,
    @ColumnInfo(name = "bytes_total") val bytesTotal: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** Streaming jobs: the provider's track id and ISRC, which the acquirer and enrichment need. */
    @ColumnInfo(name = "remote_id") val remoteId: String? = null,
    val isrc: String? = null,
)

@Entity(tableName = "import_job")
data class ImportJob(
    @PrimaryKey val id: String,
    val source: String,
    val state: String,
    val total: Int,
    val matched: Int,
    val missing: Int,
    val error: String?,
    @ColumnInfo(name = "started_at") val startedAt: Long,
)

/** One unfinished file operation. See Library.journalled for the protocol. */
@Entity(tableName = "journal")
data class Journal(
    @PrimaryKey val id: String,
    val kind: String,
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "from_name") val fromName: String,
    @ColumnInfo(name = "to_name") val toName: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** JSON provenance needed to finish an interrupted ingest without losing its credits. */
    val provenance: String? = null,
)

object JournalKind {
    const val RENAME = "rename"
    const val TRASH = "trash"
    const val RESTORE = "restore"
    const val PURGE = "purge"
    const val INGEST = "ingest"
}

data class PlaylistSummary(@Embedded val playlist: Playlist, val count: Int)

/** An entry and its song; song is null for an entry that was never matched or whose song was purged. */
data class EntryWithSong(
    @Embedded val entry: PlaylistEntry,
    @Relation(parentColumn = "song_id", entityColumn = "id") val song: Song?,
)

/** A playlist entry's download job without its byte counts, which change every second while it runs. */
data class EntryDownloadState(val id: String, val entryId: String, val state: String, val error: String?)

@Dao
interface LibraryDao {
    @Query("SELECT * FROM song WHERE state != 'trashed' ORDER BY title COLLATE NOCASE")
    fun songs(): Flow<List<Song>>

    @Query("SELECT * FROM song WHERE state = 'trashed' ORDER BY trashed_at DESC")
    fun trashed(): Flow<List<Song>>

    @Query("SELECT * FROM song WHERE state != 'trashed'")
    suspend fun liveSongs(): List<Song>

    @Query("SELECT * FROM song WHERE id = :id")
    suspend fun song(id: String): Song?

    @Query("SELECT * FROM song WHERE id IN (:ids)")
    suspend fun songsByIds(ids: List<String>): List<Song>

    @Query("SELECT * FROM song WHERE file_name = :name")
    suspend fun songByName(name: String): Song?

    @Query("SELECT * FROM song WHERE state = 'trashed' AND trashed_at < :before")
    suspend fun trashedBefore(before: Long): List<Song>

    @Query("SELECT DISTINCT p.name FROM playlist p JOIN playlist_entry e ON e.playlist_id = p.id WHERE e.song_id = :songId ORDER BY p.name")
    suspend fun playlistNamesUsing(songId: String): List<String>

    @Insert suspend fun insert(song: Song)
    @Update suspend fun update(song: Song)

    @Query("UPDATE song SET file_name = :name WHERE id = :id")
    suspend fun setFileName(id: String, name: String)

    @Query("UPDATE song SET state = 'trashed', file_name = :trashName, trashed_name = :oldName, trashed_at = :at WHERE id = :id")
    suspend fun markTrashed(id: String, oldName: String, trashName: String, at: Long)

    @Query("UPDATE song SET state = 'present', file_name = :name, trashed_name = NULL, trashed_at = NULL WHERE id = :id")
    suspend fun markRestored(id: String, name: String)

    @Query("DELETE FROM song WHERE id = :id")
    suspend fun deleteSong(id: String)

    // Spec: on purge, entries with a wanted_title become missing (FK sets song_id NULL); the rest go.
    @Query("DELETE FROM playlist_entry WHERE song_id IS NULL AND wanted_title IS NULL")
    suspend fun deleteEmptyEntries()

    // Positions have no gaps: each entry's position = number of entries before it in its playlist.
    @Query("""UPDATE playlist_entry SET position = (SELECT COUNT(*) FROM playlist_entry e
              WHERE e.playlist_id = playlist_entry.playlist_id AND e.position < playlist_entry.position)""")
    suspend fun renumberEntries()

    @Query("SELECT * FROM duplicate_decision") suspend fun decisions(): List<DuplicateDecision>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(decision: DuplicateDecision)
    @Query("UPDATE playlist_entry SET song_id = :to WHERE song_id = :from") suspend fun moveEntries(from: String, to: String)

    @Query("SELECT * FROM download_job ORDER BY created_at")
    fun downloads(): Flow<List<DownloadJob>>

    @Query("SELECT * FROM download_job WHERE id = :id")
    suspend fun downloadJob(id: String): DownloadJob?

    @Query("SELECT * FROM song WHERE remote_id = :remoteId AND state = 'present' LIMIT 1")
    suspend fun downloadedSong(remoteId: String): Song?

    @Query("UPDATE song SET remote_id = :remoteId WHERE id = :songId")
    suspend fun setSongRemoteId(songId: String, remoteId: String)

    @Query("SELECT COUNT(*) FROM download_job WHERE state IN ('queued', 'running', 'waiting')")
    fun activeDownloadCount(): Flow<Int>

    @Query("SELECT id, entry_id AS entryId, state, error FROM download_job WHERE entry_id IN (SELECT id FROM playlist_entry WHERE playlist_id = :playlistId) ORDER BY created_at")
    fun entryDownloadStates(playlistId: String): Flow<List<EntryDownloadState>>

    @Query("SELECT * FROM download_job WHERE state IN ('queued', 'running') ORDER BY created_at")
    suspend fun pendingDownloads(): List<DownloadJob>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: DownloadJob)

    @Query("UPDATE download_job SET state = 'failed', error = :reason WHERE state IN ('queued', 'running', 'waiting')")
    suspend fun failPendingDownloads(reason: String)

    @Query("UPDATE download_job SET state = 'queued' WHERE id IN (SELECT id FROM download_job WHERE state = 'waiting' ORDER BY created_at LIMIT :count)")
    suspend fun releaseWaitingDownloads(count: Int): Int

    @Query("SELECT COUNT(*) FROM download_job WHERE state = 'waiting'")
    suspend fun waitingDownloadCount(): Int

    @Query("UPDATE download_job SET state = 'queued' WHERE state = 'running'")
    suspend fun requeueRunningDownloads()

    @Query("UPDATE download_job SET bytes_done = :done, bytes_total = :total WHERE id = :id")
    suspend fun setDownloadProgress(id: String, done: Long, total: Long?)

    // A running job is the worker's; it is never deleted under it.
    @Query("DELETE FROM download_job WHERE id = :id AND state != 'running'")
    suspend fun deleteDownload(id: String): Int

    @Query("DELETE FROM download_job WHERE state = 'done'")
    suspend fun clearFinishedDownloads()

    // Restoring a backup: everything out, then the backup's rows in. Entries are cleared by name, not left to
    // the FK cascade: a damaged library can hold entries without a playlist, and it must still be restorable.
    @Query("SELECT * FROM song") suspend fun allSongs(): List<Song>
    @Query("SELECT * FROM playlist_entry") suspend fun allEntries(): List<PlaylistEntry>
    @Query("DELETE FROM playlist_entry") suspend fun clearEntries()
    @Query("DELETE FROM playlist") suspend fun clearPlaylists()
    @Query("DELETE FROM song") suspend fun clearSongs()
    @Query("DELETE FROM duplicate_decision") suspend fun clearDecisions()
    @Query("DELETE FROM download_job") suspend fun clearDownloads()
    @Query("DELETE FROM journal") suspend fun clearJournal()

    @Query("SELECT * FROM journal") suspend fun journal(): List<Journal>
    @Insert suspend fun insert(row: Journal)
    @Query("DELETE FROM journal WHERE id = :id") suspend fun deleteJournal(id: String)

    @Insert suspend fun insert(playlist: Playlist)
    @Insert suspend fun insert(entry: PlaylistEntry)
    @Update suspend fun update(entry: PlaylistEntry)
    @Update suspend fun update(playlist: Playlist)

    @Query("SELECT p.*, (SELECT COUNT(*) FROM playlist_entry e WHERE e.playlist_id = p.id) AS count FROM playlist p ORDER BY p.name COLLATE NOCASE")
    fun playlistSummaries(): Flow<List<PlaylistSummary>>

    @Query("SELECT * FROM playlist") suspend fun allPlaylists(): List<Playlist>
    @Query("SELECT * FROM playlist WHERE id = :id") suspend fun playlist(id: String): Playlist?
    @Query("SELECT * FROM playlist WHERE name = :name") suspend fun playlistByName(name: String): Playlist?
    @Query("DELETE FROM playlist WHERE id = :id") suspend fun deletePlaylist(id: String)

    @Query("SELECT * FROM playlist_entry WHERE id = :id")
    suspend fun entry(id: String): PlaylistEntry?

    @Query("SELECT * FROM playlist_entry WHERE playlist_id = :playlistId ORDER BY position")
    suspend fun entries(playlistId: String): List<PlaylistEntry>

    @Transaction
    @Query("SELECT * FROM playlist_entry WHERE playlist_id = :playlistId ORDER BY position")
    fun entriesWithSongs(playlistId: String): Flow<List<EntryWithSong>>

    @Transaction
    @Query("SELECT * FROM playlist_entry WHERE playlist_id = :playlistId ORDER BY position")
    suspend fun entriesWithSongsNow(playlistId: String): List<EntryWithSong>

    @Query("SELECT COUNT(*) FROM playlist_entry WHERE playlist_id = :playlistId")
    suspend fun entryCount(playlistId: String): Int

    @Query("DELETE FROM playlist_entry WHERE song_id IS NULL AND expires_at IS NOT NULL AND expires_at < :now")
    suspend fun deleteExpiredEntries(now: Long): Int

    @Query("SELECT * FROM playlist_entry WHERE song_id IS NULL AND wanted_title IS NOT NULL")
    suspend fun wantedEntries(): List<PlaylistEntry>

    @Query("UPDATE playlist_entry SET song_id = :songId WHERE id = :entryId")
    suspend fun setEntrySong(entryId: String, songId: String)

    @Query("DELETE FROM playlist_entry WHERE id IN (:ids)") suspend fun deleteEntries(ids: List<String>)
    @Query("UPDATE playlist_entry SET position = :position WHERE id = :id") suspend fun setPosition(id: String, position: Int)
}

@Database(
    entities = [Song::class, Playlist::class, PlaylistEntry::class, DuplicateDecision::class, ImportJob::class, Journal::class, DownloadJob::class],
    version = AhoyDb.VERSION,
    exportSchema = true,
)
abstract class AhoyDb : RoomDatabase() {
    abstract fun dao(): LibraryDao

    companion object {
        const val VERSION = 6

        /** [name]: a database name, or the full path of a file elsewhere (a backup). */
        fun open(context: Context, name: String): AhoyDb = Room.databaseBuilder(context, AhoyDb::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .build()

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE journal ADD COLUMN provenance TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlist_entry ADD COLUMN wanted_source TEXT")
                db.execSQL("ALTER TABLE playlist_entry ADD COLUMN wanted_remote_id TEXT")
                db.execSQL("ALTER TABLE playlist_entry ADD COLUMN wanted_page_url TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `download_job` (
                    `id` TEXT NOT NULL, `source` TEXT NOT NULL, `url` TEXT NOT NULL,
                    `allowed_hosts` TEXT NOT NULL, `checksum_algorithm` TEXT, `checksum_hex` TEXT,
                    `format` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL,
                    `album` TEXT, `duration_ms` INTEGER, `page_url` TEXT, `licence_url` TEXT,
                    `credit` TEXT, `entry_id` TEXT, `state` TEXT NOT NULL, `error` TEXT,
                    `song_id` TEXT, `bytes_done` INTEGER NOT NULL, `bytes_total` INTEGER,
                    `created_at` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_job_entry_id` ON `download_job` (`entry_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_job_state` ON `download_job` (`state`)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_job ADD COLUMN remote_id TEXT")
                db.execSQL("ALTER TABLE download_job ADD COLUMN isrc TEXT")
            }
        }

        /** Songs remember the track they were downloaded for, so clearing download history keeps the link. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE song ADD COLUMN remote_id TEXT")
                db.execSQL("""UPDATE song SET remote_id = (SELECT j.remote_id FROM download_job j
                    WHERE j.song_id = song.id AND j.state = 'done' AND j.remote_id IS NOT NULL ORDER BY j.created_at LIMIT 1)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_remote_id` ON `song` (`remote_id`)")
            }
        }
    }
}
