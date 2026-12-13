package app.jukebox.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import app.jukebox.themes.TrackFact

data class CountRow(val themeId: Long, val n: Int)

data class TrackTagPair(val trackId: Long, val tagId: Long)

@Dao
interface ThemeDao {
    @Insert
    suspend fun insert(theme: Theme): Long

    @Update
    suspend fun update(theme: Theme)

    @Query("SELECT * FROM theme WHERE id = :id")
    suspend fun get(id: Long): Theme?

    @Query("SELECT * FROM theme WHERE normalizedName = :normalizedName")
    suspend fun findByName(normalizedName: String): Theme?

    @Query("SELECT * FROM theme ORDER BY archived, lower(name)")
    suspend fun all(): List<Theme>

    @Query("SELECT COUNT(*) FROM theme")
    suspend fun count(): Int

    // --- reglas ---

    @Insert
    suspend fun insertRules(rules: List<ThemeRule>)

    @Query("DELETE FROM theme_rule WHERE themeId = :themeId")
    suspend fun deleteRules(themeId: Long)

    @Query("SELECT * FROM theme_rule WHERE themeId = :themeId ORDER BY position, id")
    suspend fun rules(themeId: Long): List<ThemeRule>

    /** Una etiqueta fusionada en otra: las reglas que la usaban pasan a la etiqueta destino. */
    @Query("UPDATE theme_rule SET tagId = :into WHERE tagId = :from")
    suspend fun retargetTag(from: Long, into: Long)

    @Query("SELECT themeId, COUNT(*) AS n FROM theme_rule GROUP BY themeId")
    suspend fun ruleCounts(): List<CountRow>

    // --- overrides ---

    @Upsert
    suspend fun putOverride(override: ThemeTrackOverride)

    @Insert
    suspend fun insertOverrides(overrides: List<ThemeTrackOverride>)

    @Query("DELETE FROM theme_track_override WHERE themeId = :themeId AND trackId = :trackId")
    suspend fun deleteOverride(themeId: Long, trackId: Long): Int

    @Query("SELECT * FROM theme_track_override WHERE themeId = :themeId ORDER BY createdAt, trackId")
    suspend fun overrides(themeId: Long): List<ThemeTrackOverride>

    /** relink: las excepciones de la fila nueva pasan a la antigua; si la antigua ya tenía una, se conserva la antigua. */
    @Query("UPDATE OR IGNORE theme_track_override SET trackId = :to WHERE trackId = :from")
    suspend fun repointOverrides(from: Long, to: Long)

    @Query("SELECT themeId, COUNT(*) AS n FROM theme_track_override GROUP BY themeId")
    suspend fun overrideCounts(): List<CountRow>

    // --- entradas de la evaluación ---

    @Query("SELECT id, COALESCE(releaseYearManual, releaseYear) AS year, available, blocked FROM track")
    suspend fun trackFacts(): List<TrackFact>

    @Query("SELECT trackId, tagId FROM track_tag WHERE tagId IN (:tagIds)")
    suspend fun tagPairs(tagIds: List<Long>): List<TrackTagPair>

    @Query("SELECT id FROM track ORDER BY lower(artist), lower(title), id")
    suspend fun orderedTrackIds(): List<Long>
}

@Dao
interface SessionDao {
    @Insert
    suspend fun insert(session: MusicSession): Long

    @Update
    suspend fun update(session: MusicSession)

    @Query("SELECT * FROM music_session WHERE id = :id")
    suspend fun get(id: Long): MusicSession?

    @Query("SELECT * FROM music_session WHERE status = 'ACTIVE' LIMIT 1")
    suspend fun active(): MusicSession?

    @Query("SELECT * FROM music_session ORDER BY id DESC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<MusicSession>

    @Query("SELECT COUNT(*) FROM music_session")
    suspend fun count(): Int

    @Upsert
    suspend fun putTracks(rows: List<SessionTrack>)

    @Query("DELETE FROM session_track WHERE musicSessionId = :sessionId AND trackId IN (:trackIds)")
    suspend fun deleteTracks(sessionId: Long, trackIds: List<Long>)

    @Query("SELECT trackId, origin FROM session_track WHERE musicSessionId = :sessionId")
    suspend fun trackOrigins(sessionId: Long): List<SessionTrackOrigin>

    @Query("UPDATE OR IGNORE session_track SET trackId = :to WHERE trackId = :from")
    suspend fun repointTracks(from: Long, to: Long)

    @Query("SELECT trackId FROM session_track WHERE musicSessionId = :sessionId AND trackId IN (:trackIds)")
    suspend fun members(sessionId: Long, trackIds: List<Long>): List<Long>

    @Query("SELECT COUNT(*) FROM session_track WHERE musicSessionId = :sessionId")
    suspend fun selectedCount(sessionId: Long): Int

    /** Catálogo votable ahora: la selección de la sesión ∩ pistas reproducibles. */
    @Query(
        "SELECT COUNT(*) FROM session_track s JOIN track t ON t.id = s.trackId " +
            "WHERE s.musicSessionId = :sessionId AND t.available = 1 AND t.blocked = 0",
    )
    suspend fun votableCount(sessionId: Long): Int
}

data class SessionTrackOrigin(val trackId: Long, val origin: String)
