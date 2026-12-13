package app.jukebox.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface AppStateDao {
    @Query("SELECT * FROM app_state WHERE id = 1")
    suspend fun get(): AppState?

    @Upsert
    suspend fun put(state: AppState)

    @Query(
        "INSERT INTO app_state(id, activeMusicSessionId, playerDesiredState, epoch) VALUES(1, :sessionId, 'STOPPED', 0) " +
            "ON CONFLICT(id) DO UPDATE SET activeMusicSessionId = :sessionId",
    )
    suspend fun setActiveSession(sessionId: Long?)

    @Query(
        "INSERT INTO app_state(id, activeMusicSessionId, playerDesiredState, epoch) VALUES(1, NULL, :state, 0) " +
            "ON CONFLICT(id) DO UPDATE SET playerDesiredState = :state",
    )
    suspend fun setDesiredState(state: String)

    /** Arrancar una sesión implica querer música: solo se pasa de STOPPED a PLAYING, una pausa explícita se respeta. */
    @Query("UPDATE app_state SET playerDesiredState = 'PLAYING' WHERE playerDesiredState = 'STOPPED'")
    suspend fun playIfStopped()
}

@Dao
interface ClientDao {
    @Query(
        "INSERT INTO client(ip, createdAt, lastSeenAt, lastVoteAt) VALUES(:ip, :now, :now, NULL) " +
            "ON CONFLICT(ip) DO UPDATE SET lastSeenAt = :now",
    )
    suspend fun touch(ip: String, now: Long)

    @Query("SELECT * FROM client WHERE ip = :ip")
    suspend fun get(ip: String): Client?

    /**
     * Cooldown atómico: una sola sentencia condicional. 0 filas afectadas ⇒ el cliente sigue en espera.
     * `touch` previo garantiza que la fila existe.
     */
    @Query("UPDATE client SET lastVoteAt = :now WHERE ip = :ip AND (lastVoteAt IS NULL OR lastVoteAt <= :now - :intervalMs)")
    suspend fun tryVote(ip: String, now: Long, intervalMs: Long): Int

    /**
     * Reembolso del cooldown de quien tiene voto vigente en esas pistas, solo si ese voto es el último que emitió: un voto anulado
     * más antiguo no devuelve el derecho a votar si después votó otra cosa. Ejecutar ANTES de borrar `active_vote`.
     */
    @Query(
        "UPDATE client SET lastVoteAt = NULL WHERE EXISTS (SELECT 1 FROM active_vote v WHERE v.clientIp = client.ip " +
            "AND v.musicSessionId = :sessionId AND v.trackId IN (:trackIds) AND v.castAt = client.lastVoteAt)",
    )
    suspend fun refundForTracks(sessionId: Long, trackIds: List<Long>)

    @Query("UPDATE client SET lastVoteAt = NULL WHERE ip IN (SELECT clientIp FROM active_vote WHERE musicSessionId = :sessionId)")
    suspend fun refundSession(sessionId: Long)
}

@Dao
interface AdminAuthDao {
    @Query("SELECT * FROM admin_credential WHERE id = 1")
    suspend fun credential(): AdminCredential?

    @Upsert
    suspend fun putCredential(credential: AdminCredential)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSession(session: AdminSession)

    @Query("SELECT * FROM admin_session WHERE tokenHash = :hash")
    suspend fun session(hash: String): AdminSession?

    @Query("UPDATE admin_session SET lastUsedAt = :now WHERE tokenHash = :hash")
    suspend fun touchSession(hash: String, now: Long)

    @Query("DELETE FROM admin_session WHERE tokenHash = :hash")
    suspend fun deleteSession(hash: String)

    @Query("DELETE FROM admin_session")
    suspend fun deleteAllSessions()

    @Query("DELETE FROM admin_session WHERE tokenHash != :keep")
    suspend fun deleteSessionsExcept(keep: String)

    @Query("DELETE FROM admin_session WHERE expiresAt <= :now")
    suspend fun deleteExpired(now: Long)
}

@Dao
interface AuditDao {
    @Insert
    suspend fun insert(entry: AuditEntry)

    @Query("SELECT * FROM audit_log ORDER BY id DESC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<AuditEntry>

    @Query("SELECT COUNT(*) FROM audit_log")
    suspend fun count(): Int
}
