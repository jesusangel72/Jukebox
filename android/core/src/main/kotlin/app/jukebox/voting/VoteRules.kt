package app.jukebox.voting

import app.jukebox.errors.ApiError
import app.jukebox.library.Text
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.Track
import app.jukebox.settings.AppSettings
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Candidata al ranking de votadas. */
data class Candidate(val trackId: Long, val score: Int, val oldestCastAt: Long, val lastPlayedAt: Long?)

object QueueOrdering {
    /**
     * Orden determinista de las pistas votadas (docs/voting-rules.md §5.2): más votos primero; empate según
     * `tieBreak`; y por último `trackId`, de modo que el orden nunca es ambiguo ni aleatorio.
     */
    fun rank(candidates: List<Candidate>, tieBreak: String): List<Candidate> {
        val byScore = compareByDescending<Candidate> { it.score }
        val tie = if (tieBreak == "LEAST_RECENTLY_PLAYED") {
            compareBy<Candidate> { it.lastPlayedAt ?: Long.MIN_VALUE }.thenBy { it.oldestCastAt }
        } else {
            compareBy<Candidate> { it.oldestCastAt }
        }
        return candidates.sortedWith(byScore.then(tie).thenBy { it.trackId })
    }
}

/** Motivo por el que una pista no se puede votar ahora. El orden de los casos es el de comprobación de `cast`. */
sealed class Blocker(val state: String, val code: String, val status: Int) {
    open val retryAfterMs: Long? = null
    open val reason: String? = null

    class Current : Blocker("CURRENT", "TRACK_LOCKED", 409) { override val reason = "CURRENT" }
    class Next : Blocker("NEXT", "TRACK_LOCKED", 409) { override val reason = "NEXT" }
    class RecentlyPlayed(override val retryAfterMs: Long) : Blocker("RECENTLY_PLAYED", "TRACK_RECENTLY_PLAYED", 409)
    class ArtistCooldown : Blocker("ARTIST_COOLDOWN", "ARTIST_RECENTLY_PLAYED", 409)
    class QueueFull : Blocker("QUEUE_FULL", "QUEUE_FULL", 409)

    fun toError(): ApiError {
        val message = when (this) {
            is Current -> "Esa canción está sonando ahora"
            is Next -> "Esa canción es la siguiente en sonar"
            is RecentlyPlayed -> "Esa canción ha sonado hace poco"
            is ArtistCooldown -> "Ha sonado hace poco un tema de ese artista"
            is QueueFull -> "La cola de canciones votadas está llena"
        }
        return ApiError(
            code, status, message, retryAfterMs = retryAfterMs,
            details = reason?.let { r -> buildJsonObject { put("reason", r) } },
        )
    }
}

/**
 * Foto del estado necesario para decidir si una pista es votable. Se construye una vez y sirve tanto para `cast`
 * (una pista) como para listar el catálogo (una página), de modo que lo que se muestra y lo que se acepta coinciden.
 */
class VoteContext(
    private val settings: AppSettings,
    private val now: Long,
    private val playingTrack: Long?,
    private val reservedTrack: Long?,
    private val recentArtists: Set<String>,
    private val votedTracks: Set<Long>,
    /** Votos vigentes de este cliente por pista. Votar la misma otra vez está permitido: los votos se acumulan. */
    private val myVotes: Map<Long, Int>,
) {
    fun myVotesFor(trackId: Long): Int = myVotes[trackId] ?: 0

    /** Motivos que impiden *reproducir* la pista como siguiente (lo mismo vale para votarla). */
    fun playBlocker(t: Track): Blocker? {
        if (t.id == playingTrack) return Blocker.Current()
        if (t.id == reservedTrack) return Blocker.Next()
        return repeatBlocker(t)
    }

    fun blocker(t: Track): Blocker? {
        playBlocker(t)?.let { return it }
        // Votar una pista que ya está pendiente siempre es posible; solo se limita meter pistas nuevas en la cola.
        if (t.id !in votedTracks && votedTracks.size >= settings.maxPendingTracks) return Blocker.QueueFull()
        return null
    }

    /** Reglas de repetición (pista y artista). También se aplican al reservar la siguiente. */
    fun repeatBlocker(t: Track): Blocker? {
        val repeatMs = settings.trackRepeatMinutes * 60_000L
        t.lastPlayedAt?.let { last ->
            if (repeatMs > 0 && now - last < repeatMs) return Blocker.RecentlyPlayed(last + repeatMs - now)
        }
        if (settings.artistRepeatCount > 0 && t.artist.isNotBlank() && Text.normalize(t.artist) in recentArtists) return Blocker.ArtistCooldown()
        return null
    }

    companion object {
        suspend fun build(db: AppDatabase, settings: AppSettings, now: Long, sessionId: Long, ip: String?): VoteContext {
            val artists = if (settings.artistRepeatCount > 0) db.queue().recentArtists(settings.artistRepeatCount) else emptyList()
            return VoteContext(
                settings, now,
                playingTrack = db.queue().playing()?.trackId,
                reservedTrack = db.queue().reserved()?.trackId,
                recentArtists = artists.filter { it.isNotBlank() }.mapTo(HashSet()) { Text.normalize(it) },
                votedTracks = db.votes().scores(sessionId).mapTo(HashSet()) { it.trackId },
                myVotes = ip?.let { db.votes().activeOf(sessionId, it).associate { r -> r.trackId to r.score } }.orEmpty(),
            )
        }
    }
}
