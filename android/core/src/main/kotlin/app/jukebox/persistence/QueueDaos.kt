package app.jukebox.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert

data class ScoreRow(val trackId: Long, val score: Int, val oldest: Long)

@Dao
interface VoteDao {
    @Insert
    suspend fun insert(vote: Vote): Long

    @Query("SELECT * FROM vote WHERE clientIp = :ip AND idempotencyKey = :key")
    suspend fun byKey(ip: String, key: String): Vote?

    @Query("UPDATE vote SET status = :status, closedAt = :now, closedReason = :reason WHERE id = :id")
    suspend fun close(id: Long, status: String, now: Long, reason: String)

    @Insert
    suspend fun putActive(vote: ActiveVote)

    /** Votos vigentes de un cliente por pista (puede tener varios, también en la misma pista). */
    @Query("SELECT trackId, COUNT(*) AS score, MIN(castAt) AS oldest FROM active_vote WHERE musicSessionId = :sessionId AND clientIp = :ip GROUP BY trackId")
    suspend fun activeOf(sessionId: Long, ip: String): List<ScoreRow>

    @Query("SELECT trackId, COUNT(*) AS score, MIN(castAt) AS oldest FROM active_vote WHERE musicSessionId = :sessionId GROUP BY trackId")
    suspend fun scores(sessionId: Long): List<ScoreRow>

    @Query("SELECT COUNT(*) FROM active_vote WHERE musicSessionId = :sessionId AND trackId = :trackId")
    suspend fun scoreOf(sessionId: Long, trackId: Long): Int

    @Query("SELECT COUNT(DISTINCT trackId) FROM active_vote WHERE musicSessionId = :sessionId")
    suspend fun votedTrackCount(sessionId: Long): Int

    // --- anulación / consumo: cerrar en el historial ANTES de borrar el voto vigente ---

    @Query(
        "UPDATE vote SET status = :status, closedAt = :now, closedReason = :reason " +
            "WHERE id IN (SELECT voteId FROM active_vote WHERE musicSessionId = :sessionId AND trackId IN (:trackIds))",
    )
    suspend fun closeForTracks(sessionId: Long, trackIds: List<Long>, status: String, now: Long, reason: String)

    @Query("DELETE FROM active_vote WHERE musicSessionId = :sessionId AND trackId IN (:trackIds)")
    suspend fun deleteActiveForTracks(sessionId: Long, trackIds: List<Long>): Int

    @Query(
        "UPDATE vote SET status = :status, closedAt = :now, closedReason = :reason " +
            "WHERE id IN (SELECT voteId FROM active_vote WHERE musicSessionId = :sessionId)",
    )
    suspend fun closeForSession(sessionId: Long, status: String, now: Long, reason: String)

    @Query("DELETE FROM active_vote WHERE musicSessionId = :sessionId")
    suspend fun deleteActiveForSession(sessionId: Long): Int

    /** Borrado definitivo: el historial de votos de esas pistas se pierde (el administrador lo confirma antes). */
    @Query("DELETE FROM vote WHERE trackId IN (:trackIds)")
    suspend fun deleteHistoryForTracks(trackIds: List<Long>): Int

    // --- reparación de referencias (relink) ---

    @Query("UPDATE vote SET trackId = :to WHERE trackId = :from")
    suspend fun repointVotes(from: Long, to: Long)

    @Query("UPDATE active_vote SET trackId = :to WHERE trackId = :from")
    suspend fun repointActive(from: Long, to: Long)
}

@Dao
interface QueueDao {
    @Insert
    suspend fun insert(entry: QueueEntry): Long

    @Update
    suspend fun update(entry: QueueEntry)

    @Query("SELECT * FROM queue_entry WHERE id = :id")
    suspend fun get(id: Long): QueueEntry?

    @Query("SELECT * FROM queue_entry WHERE status = 'PLAYING' LIMIT 1")
    suspend fun playing(): QueueEntry?

    @Query("SELECT * FROM queue_entry WHERE status = 'RESERVED' ORDER BY id LIMIT 1")
    suspend fun reserved(): QueueEntry?

    @Query(
        "SELECT * FROM queue_entry WHERE musicSessionId = :sessionId AND kind = 'ADMIN' AND status = 'PENDING' " +
            "ORDER BY CASE lane WHEN 'PRIORITY' THEN 0 ELSE 1 END, position, id",
    )
    suspend fun pendingAdmin(sessionId: Long): List<QueueEntry>

    @Query("SELECT COALESCE(MAX(position), 0) FROM queue_entry WHERE musicSessionId = :sessionId AND kind = 'ADMIN' AND lane = :lane AND status IN ('PENDING', 'RESERVED')")
    suspend fun maxPosition(sessionId: Long, lane: String): Int

    /** Única vía a PLAYING: solo si está RESERVED y no hay otra sonando. 0 filas ⇒ transición rechazada. */
    @Query(
        "UPDATE queue_entry SET status = 'PLAYING', startedAt = :now, voteCountAtStart = :votes " +
            "WHERE id = :id AND status = 'RESERVED' AND NOT EXISTS (SELECT 1 FROM queue_entry WHERE status = 'PLAYING')",
    )
    suspend fun startIf(id: Long, now: Long, votes: Int): Int

    @Query("SELECT t.artist FROM queue_entry q JOIN track t ON t.id = q.trackId WHERE q.startedAt IS NOT NULL ORDER BY q.startedAt DESC, q.id DESC LIMIT :n")
    suspend fun recentArtists(n: Int): List<String>

    @Query("SELECT status FROM queue_entry WHERE status IN ('PLAYED', 'FAILED') ORDER BY endedAt DESC, id DESC LIMIT :n")
    suspend fun lastOutcomes(n: Int): List<String>

    @Query("SELECT * FROM queue_entry WHERE status IN ('PLAYED', 'SKIPPED', 'FAILED') ORDER BY id DESC LIMIT :n")
    suspend fun history(n: Int): List<QueueEntry>

    @Query("SELECT * FROM queue_entry WHERE status IN ('PLAYING', 'RESERVED') ORDER BY id")
    suspend fun inFlight(): List<QueueEntry>

    @Query("SELECT * FROM queue_entry WHERE kind = 'ADMIN' AND status = 'PENDING' ORDER BY id")
    suspend fun allPendingAdmin(): List<QueueEntry>

    @Query("UPDATE queue_entry SET musicSessionId = :to WHERE id = :id")
    suspend fun reassign(id: Long, to: Long)

    // --- reparación de referencias (relink) ---

    @Query("UPDATE queue_entry SET trackId = :to WHERE trackId = :from")
    suspend fun repointTrack(from: Long, to: Long)

    /** Borrado definitivo de pista: también borra su historial de reproducción (el administrador lo confirma antes). */
    @Query("DELETE FROM queue_entry WHERE trackId IN (:trackIds)")
    suspend fun deleteForTracks(trackIds: List<Long>): Int
}

@Dao
interface SettingsDao {
    @Query("SELECT * FROM settings WHERE id = 1")
    suspend fun get(): SettingsRow?

    @Upsert
    suspend fun put(row: SettingsRow)
}
