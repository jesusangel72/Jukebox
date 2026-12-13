package app.jukebox.admin

import app.jukebox.time.Clock
import java.util.concurrent.ConcurrentHashMap

/** Cubo de fichas por clave (IP). `tryTake` devuelve 0 si pasa, o los ms hasta poder reintentar. */
class TokenBuckets(private val clock: Clock, private val capacity: Int, private val refillPerSec: Double) {
    private class Bucket(var tokens: Double, var updatedAt: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun tryTake(key: String): Long {
        val now = clock.nowMs()
        if (buckets.size > MAX_KEYS) prune(now)
        val b = buckets.computeIfAbsent(key) { Bucket(capacity.toDouble(), now) }
        synchronized(b) {
            b.tokens = minOf(capacity.toDouble(), b.tokens + (now - b.updatedAt) / 1000.0 * refillPerSec)
            b.updatedAt = now
            if (b.tokens >= 1.0) {
                b.tokens -= 1.0
                return 0
            }
            return ((1.0 - b.tokens) / refillPerSec * 1000).toLong().coerceAtLeast(1)
        }
    }

    // ponytail: poda completa O(n) al superar MAX_KEYS; suficiente para una LAN de decenas de clientes.
    private fun prune(now: Long) {
        buckets.entries.removeIf { (_, b) -> synchronized(b) { b.tokens + (now - b.updatedAt) / 1000.0 * refillPerSec >= capacity } }
    }

    private companion object {
        const val MAX_KEYS = 10_000
    }
}

/**
 * Freno a la fuerza bruta (login y alta). Tras [maxFailures] fallos de una IP dentro de [windowMs] la IP queda
 * bloqueada [lockMs]; además un tope global frena ataques distribuidos desde varias IPs.
 */
class AttemptThrottle(
    private val clock: Clock,
    private val maxFailures: Int = 5,
    private val windowMs: Long = 15 * 60_000,
    private val lockMs: Long = 5 * 60_000,
    private val globalMaxFailures: Int = 30,
    private val globalWindowMs: Long = 10 * 60_000,
    private val globalLockMs: Long = 60_000,
) {
    private class Entry(var failures: Int = 0, var windowStart: Long = 0, var lockedUntil: Long = 0)

    private val perIp = ConcurrentHashMap<String, Entry>()
    private val global = Entry()

    /** 0 si se puede intentar; si no, ms de espera. */
    fun blockedForMs(ip: String): Long {
        val now = clock.nowMs()
        val local = perIp[ip]?.let { synchronized(it) { it.lockedUntil - now } } ?: 0
        val g = synchronized(global) { global.lockedUntil - now }
        return maxOf(local, g, 0)
    }

    fun failure(ip: String) {
        val now = clock.nowMs()
        register(perIp.computeIfAbsent(ip) { Entry() }, now, maxFailures, windowMs, lockMs)
        register(global, now, globalMaxFailures, globalWindowMs, globalLockMs)
    }

    fun success(ip: String) {
        perIp.remove(ip)
    }

    private fun register(e: Entry, now: Long, max: Int, window: Long, lock: Long) = synchronized(e) {
        if (now - e.windowStart > window) {
            e.failures = 0
            e.windowStart = now
        }
        if (++e.failures >= max) {
            e.lockedUntil = now + lock
            e.failures = 0
            e.windowStart = now
        }
    }
}
