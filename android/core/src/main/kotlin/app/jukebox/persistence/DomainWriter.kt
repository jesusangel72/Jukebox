package app.jukebox.persistence

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.jukebox.events.Event
import app.jukebox.events.EventBus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Punto único de escritura de dominio (ADR-06). Cada llamada es una transacción `BEGIN IMMEDIATE`;
 * los eventos emitidos con [Scope.emit] se publican solo si la transacción confirma.
 */
private val FULL_STATE = setOf("queue.updated", "votes.updated", "themes.updated", "library.updated", "tags.updated")

class DomainWriter(private val db: AppDatabase, private val events: EventBus) {
    class Scope {
        internal val pending = mutableListOf<Event>()

        /** Los eventos de estado completo se fusionan dentro de la transacción: solo sale el último de cada tipo. */
        fun emit(type: String, data: JsonElement = JsonObject(emptyMap()), adminOnly: Boolean = false) {
            if (type in FULL_STATE) pending.removeAll { it.type == type && it.adminOnly == adminOnly }
            pending += Event(type, data, adminOnly)
        }
    }

    suspend fun <T> write(block: suspend Scope.() -> T): T {
        val scope = Scope()
        val result = db.useWriterConnection { tx -> tx.immediateTransaction { scope.block() } }
        scope.pending.forEach(events::publish)
        return result
    }
}
