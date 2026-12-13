package app.jukebox.queue

import kotlinx.serialization.Serializable

@Serializable
data class QueueTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val year: Int? = null,
)

/**
 * Elemento de la cola. `kind`: VOTED | ADMIN | AUTOFILL (en la vista pública, ADMIN se muestra como VOTED si el
 * administrador desactivó la marca). Los campos de administración solo se rellenan en la vista de administración.
 */
@Serializable
data class QueueItem(
    val track: QueueTrack,
    val kind: String,
    /** Solo si `showScores`; solo en pistas votadas. */
    val score: Int? = null,
    val position: Int? = null,
    val startedAt: Long? = null,
    /** Votada, pero ahora mismo no puede sonar (repetición): se salta sin perder sus votos. */
    val delayed: Boolean? = null,
    val entryId: Long? = null,
    val lane: String? = null,
    val status: String? = null,
    val outsideCatalog: Boolean? = null,
)

@Serializable
data class QueueState(
    val current: QueueItem?,
    val next: QueueItem?,
    val pending: List<QueueItem>,
    val pendingTotal: Int,
    val serverTime: Long,
)

@Serializable
data class PlayedItem(val entryId: Long, val track: QueueTrack, val kind: String, val status: String, val endReason: String? = null, val startedAt: Long? = null, val endedAt: Long? = null, val votes: Int? = null)

@Serializable
data class AdminQueue(val state: QueueState, val history: List<PlayedItem>)

@Serializable
data class AddToQueue(val trackId: Long, val mode: String = "END", val confirm: Boolean = false)

@Serializable
data class MoveRequest(val direction: String)

@Serializable
data class FailOutcome(val consecutiveFailures: Int, val trackDisabled: Boolean)

@Serializable
data class PlayabilityReason(val code: String, val message: String)

@Serializable
data class Playability(val playable: Boolean, val reasons: List<PlayabilityReason>)
