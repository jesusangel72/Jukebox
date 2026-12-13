package app.jukebox.events

import app.jukebox.time.Clock
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Evento de dominio. `adminOnly` lo oculta al canal público. */
data class Event(val type: String, val data: JsonElement = JsonObject(emptyMap()), val adminOnly: Boolean = false)

/**
 * Un canal de eventos con su propia secuencia. Público y administración llevan secuencias separadas
 * para que un cliente público nunca vea huecos por eventos que no recibe.
 *
 * Los suscriptores tienen un buzón acotado: si se llena (cliente lento) se cierra su canal y el
 * cliente resincroniza con GET /state. Orden y `seq` se asignan bajo el mismo cerrojo.
 */
class EventStream(private val epoch: String, private val clock: Clock, private val bufferSize: Int = 64) {
    class Subscription(val seq: Long, val messages: Channel<String>)

    private val lock = Any()
    private var seq = 0L
    private val subscribers = LinkedHashSet<Channel<String>>()

    val currentSeq: Long get() = synchronized(lock) { seq }
    val subscriberCount: Int get() = synchronized(lock) { subscribers.size }

    fun publish(type: String, data: JsonElement) = synchronized(lock) {
        seq++
        val message = envelope(type, seq, data)
        val it = subscribers.iterator()
        while (it.hasNext()) {
            val ch = it.next()
            if (ch.trySend(message).isFailure) {
                ch.close()
                it.remove()
            }
        }
    }

    /** Devuelve la secuencia actual y un canal que recibirá solo eventos posteriores a ella. */
    fun subscribe(): Subscription = synchronized(lock) {
        val ch = Channel<String>(bufferSize)
        subscribers += ch
        Subscription(seq, ch)
    }

    fun unsubscribe(sub: Subscription) = synchronized(lock) {
        subscribers -= sub.messages
        sub.messages.close()
    }

    fun hello(seq: Long, heartbeatMs: Long): String =
        envelope("hello", seq, buildJsonObject { put("heartbeatMs", heartbeatMs) })

    private fun envelope(type: String, seq: Long, data: JsonElement): String =
        buildJsonObject {
            put("v", 1)
            put("type", type)
            put("epoch", epoch)
            put("seq", seq)
            put("ts", clock.nowMs())
            put("data", data)
        }.toString()
}

class EventBus(clock: Clock) {
    /** Identificador del arranque: si cambia, el cliente descarta su estado. */
    val epoch: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(9).also { SecureRandom().nextBytes(it) })
    val public = EventStream(epoch, clock)
    val admin = EventStream(epoch, clock)

    fun publish(event: Event) {
        admin.publish(event.type, event.data)
        if (!event.adminOnly) public.publish(event.type, event.data)
    }
}

/** Secciones de la instantánea coherente (GET /state). Cada módulo registra la suya. */
class StateRegistry(private val bus: EventBus) {
    private class Section(val adminOnly: Boolean, val provider: suspend () -> JsonElement)

    private val sections = ConcurrentHashMap<String, Section>()

    fun register(name: String, adminOnly: Boolean = false, provider: suspend () -> JsonElement) {
        sections[name] = Section(adminOnly, provider)
    }

    /** `seq` se lee ANTES de construir las secciones: los eventos son estados completos, aplicar uno repetido es inocuo. */
    suspend fun snapshot(admin: Boolean): JsonObject {
        val stream = if (admin) bus.admin else bus.public
        val seq = stream.currentSeq
        val parts = sections.entries
            .filter { admin || !it.value.adminOnly }
            .sortedBy { it.key }
            .map { it.key to it.value.provider() }
        return buildJsonObject {
            put("epoch", bus.epoch)
            put("seq", seq)
            parts.forEach { (k, v) -> put(k, v) }
        }
    }
}
