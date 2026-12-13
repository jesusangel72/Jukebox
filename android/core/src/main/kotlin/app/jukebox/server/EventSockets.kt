package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.events.EventStream
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch

/** Tope de conexiones WebSocket por IP y en total (el anfitrión en loopback queda exento del tope por IP). */
class ConnectionLimiter(private val perIp: Int, private val total: Int) {
    private val byIp = ConcurrentHashMap<String, AtomicInteger>()
    private val all = AtomicInteger()

    fun tryAcquire(ip: String): Boolean {
        if (all.incrementAndGet() > total) {
            all.decrementAndGet()
            return false
        }
        val n = byIp.computeIfAbsent(ip) { AtomicInteger() }.incrementAndGet()
        if (!Ipv4.isLoopback(ip) && n > perIp) {
            release(ip)
            return false
        }
        return true
    }

    /** IPs distintas con alguna conexión abierta. */
    fun distinctIps(): Int = byIp.size

    fun release(ip: String) {
        all.decrementAndGet()
        byIp[ip]?.let { if (it.decrementAndGet() <= 0) byIp.remove(ip, it) }
    }
}

/**
 * Canal WebSocket de solo lectura para el cliente (docs/api.md §4): `hello` + eventos posteriores.
 * Si el buzón del cliente se desborda, el canal se cierra y el cliente resincroniza con GET /state.
 */
fun Route.eventSocket(path: String, app: Jukebox, stream: EventStream, limiter: ConnectionLimiter) {
    webSocket(path) {
        val ip = call.attributes[ClientIpKey]
        if (!limiter.tryAcquire(ip)) {
            close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Demasiadas conexiones"))
            return@webSocket
        }
        val sub = stream.subscribe()
        try {
            send(Frame.Text(stream.hello(sub.seq, app.limits.heartbeatMs)))
            val reader = launch {
                for (ignored in incoming) Unit // el cliente no envía nada; solo se atienden cierres y pongs
                sub.messages.close()
            }
            for (message in sub.messages) send(Frame.Text(message))
            reader.cancel()
        } finally {
            stream.unsubscribe(sub)
            limiter.release(ip)
        }
    }
}
