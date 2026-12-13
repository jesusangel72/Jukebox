package app.jukebox.persistence

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers

// Convención: las columnas SQL se llaman igual que los campos Kotlin (camelCase).
@Database(
    entities = [
        AppState::class, Client::class, AdminCredential::class, AdminSession::class, AuditEntry::class,
        Track::class, Tag::class, TrackTag::class,
        Theme::class, ThemeRule::class, ThemeTrackOverride::class, MusicSession::class, SessionTrack::class,
        Vote::class, ActiveVote::class, QueueEntry::class, SettingsRow::class, AlbumCover::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun appState(): AppStateDao
    abstract fun clients(): ClientDao
    abstract fun adminAuth(): AdminAuthDao
    abstract fun audit(): AuditDao
    abstract fun tracks(): TrackDao
    abstract fun tags(): TagDao
    abstract fun themes(): ThemeDao
    abstract fun sessions(): SessionDao
    abstract fun votes(): VoteDao
    abstract fun queue(): QueueDao
    abstract fun settings(): SettingsDao
    abstract fun covers(): CoverDao
}

/** Mismo driver SQLite empaquetado en JVM y Android: mismo motor en tests y producción. */
fun RoomDatabase.Builder<AppDatabase>.configure(): AppDatabase =
    setDriver(BundledSQLiteDriver())
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

/** v2: portadas de álbum. Solo añade una tabla; no toca ningún dato existente. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `album_cover` (`albumKey` TEXT NOT NULL, `source` TEXT NOT NULL, `mime` TEXT NOT NULL, " +
                "`data` BLOB NOT NULL, `etag` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`albumKey`))",
        )
    }
}

/** v3: los votos se acumulan. `active_vote` pasa de «una fila por cliente y sesión» a una fila por voto (clave = `voteId`). */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE `active_vote_new` (`musicSessionId` INTEGER NOT NULL, `clientIp` TEXT NOT NULL, `voteId` INTEGER NOT NULL, " +
                "`trackId` INTEGER NOT NULL, `castAt` INTEGER NOT NULL, PRIMARY KEY(`voteId`), " +
                "FOREIGN KEY(`musicSessionId`) REFERENCES `music_session`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION , " +
                "FOREIGN KEY(`voteId`) REFERENCES `vote`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION , " +
                "FOREIGN KEY(`trackId`) REFERENCES `track`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
        )
        connection.execSQL("INSERT INTO `active_vote_new` SELECT `musicSessionId`, `clientIp`, `voteId`, `trackId`, `castAt` FROM `active_vote`")
        connection.execSQL("DROP TABLE `active_vote`")
        connection.execSQL("ALTER TABLE `active_vote_new` RENAME TO `active_vote`")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_active_vote_musicSessionId_trackId` ON `active_vote` (`musicSessionId`, `trackId`)")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_active_vote_musicSessionId_clientIp` ON `active_vote` (`musicSessionId`, `clientIp`)")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_active_vote_trackId` ON `active_vote` (`trackId`)")
    }
}

