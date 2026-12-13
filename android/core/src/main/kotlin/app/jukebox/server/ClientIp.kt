package app.jukebox.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.util.AttributeKey

val ClientIpKey = AttributeKey<String>("clientIp")

/**
 * Identidad del votante = IPv4 de origen de la conexión TCP (docs/voting-rules.md §1).
 * Nunca se lee `X-Forwarded-For`. Los tests inyectan su propio resolvedor para simular varias IPs.
 */
fun interface ClientIpResolver {
    fun resolve(call: ApplicationCall): String?

    companion object {
        val Remote = ClientIpResolver { call -> call.request.origin.remoteAddress }
    }
}

object Ipv4 {
    fun parse(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val n = parts.map { p -> p.takeIf { it.length in 1..3 && it.all(Char::isDigit) }?.toInt()?.takeIf { it in 0..255 } ?: return null }
        return n.toIntArray()
    }

    fun isLoopback(ip: String) = parse(ip)?.get(0) == 127

    /** Solo loopback y rangos privados RFC 1918 (10/8, 172.16/12, 192.168/16). IPv6 y públicas se rechazan. */
    fun isAllowed(ip: String): Boolean {
        val p = parse(ip) ?: return false
        return p[0] == 127 || p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }
}
