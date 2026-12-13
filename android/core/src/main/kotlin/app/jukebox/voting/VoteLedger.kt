package app.jukebox.voting

import app.jukebox.persistence.AppDatabase
import app.jukebox.time.Clock

/**
 * Cierre de votos vigentes. Siempre dentro de una transacción de escritura.
 * Orden obligatorio por la FK: reembolsar y cerrar en el historial ANTES de borrar `active_vote`.
 */
class VoteLedger(private val db: AppDatabase, private val clock: Clock) {
    /** Anula los votos vigentes de esas pistas, reembolsa el cooldown de sus votantes y devuelve cuántos eran. */
    suspend fun voidForTracks(sessionId: Long, trackIds: Collection<Long>, reason: String): Int {
        var voided = 0
        for (chunk in trackIds.distinct().chunked(CHUNK)) {
            db.clients().refundForTracks(sessionId, chunk)
            db.votes().closeForTracks(sessionId, chunk, "VOIDED", clock.nowMs(), reason)
            voided += db.votes().deleteActiveForTracks(sessionId, chunk)
        }
        return voided
    }

    /** Anula todos los votos vigentes de la sesión (fin o cambio de temática). */
    suspend fun voidSession(sessionId: Long, reason: String): Int {
        db.clients().refundSession(sessionId)
        db.votes().closeForSession(sessionId, "VOIDED", clock.nowMs(), reason)
        return db.votes().deleteActiveForSession(sessionId)
    }

    /** La pista empieza a sonar: sus votos pasan a CONSUMED (sin reembolso: el voto se ha cumplido). */
    suspend fun consume(sessionId: Long, trackId: Long): Int {
        db.votes().closeForTracks(sessionId, listOf(trackId), "CONSUMED", clock.nowMs(), "TRACK_STARTED")
        return db.votes().deleteActiveForTracks(sessionId, listOf(trackId))
    }

    private companion object {
        const val CHUNK = 500
    }
}
