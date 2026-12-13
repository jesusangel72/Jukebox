package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.admin.TokenBuckets
import app.jukebox.errors.ApiError
import io.ktor.http.HttpHeaders
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import java.util.concurrent.ConcurrentHashMap

/**
 * Puerta común de entrada, antes de cualquier ruta:
 * 1. Solo IPv4 privada/loopback (si no, 403 NETWORK_NOT_ALLOWED).
 * 2. Bajo /api: `Origin` (si viene) debe coincidir con `Host` — defensa CSRF y de WebSocket entre sitios.
 * 3. Bajo /api: límite de tasa por IP (el propio anfitrión, loopback, queda exento).
 * 4. Registra al cliente (`client`) como mucho una vez por minuto.
 */
fun gate(app: Jukebox, resolver: ClientIpResolver) = createApplicationPlugin("ApiGate") {
    val buckets = TokenBuckets(app.clock, app.limits.requestBurst, app.limits.requestsPerSec)
    val lastTouch = ConcurrentHashMap<String, Long>()

    onCall { call ->
        val ip = resolver.resolve(call)?.takeIf(Ipv4::isAllowed)
            ?: throw ApiError.forbidden("NETWORK_NOT_ALLOWED", "Red no permitida")
        call.attributes.put(ClientIpKey, ip)

        if (!call.request.path().startsWith("/api/")) return@onCall

        call.request.headers[HttpHeaders.Origin]?.let { origin ->
            if (origin.substringAfter("://", "") != call.request.headers[HttpHeaders.Host]) {
                throw ApiError.forbidden("ORIGIN_NOT_ALLOWED", "Origen no permitido")
            }
        }

        if (!Ipv4.isLoopback(ip)) {
            val wait = buckets.tryTake(ip)
            if (wait > 0) throw ApiError.rateLimited(wait)
        }

        val now = app.clock.nowMs()
        if (now - (lastTouch[ip] ?: 0L) > TOUCH_EVERY_MS) {
            app.db.clients().touch(ip, now)
            lastTouch[ip] = now
        }
    }
}

private const val TOUCH_EVERY_MS = 60_000L
