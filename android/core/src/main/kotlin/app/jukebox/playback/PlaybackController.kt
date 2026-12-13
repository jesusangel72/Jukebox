package app.jukebox.playback

import app.jukebox.ApiJson
import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.events.Event
import app.jukebox.events.EventBus
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.QueueEntry
import app.jukebox.queue.QueueService
import app.jukebox.queue.QueueTrack
import app.jukebox.settings.SettingsService
import app.jukebox.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class PlaybackDto(
    /** STOPPED | PAUSED | IDLE (quiere sonar y no hay nada) | LOADING | PLAYING | INTERRUPTED (el sistema lo paró: llamada, otra app). */
    val status: String,
    val desired: String,
    val track: QueueTrack? = null,
    /** Solo para administración. */
    val entryId: Long? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val serverTime: Long,
    /** Solo para administración. */
    val alert: String? = null,
)

/**
 * Lleva la cola al motor de audio (docs/voting-rules.md §5.3-5.6). La base de datos manda: cada tick compara lo que tiene
 * cargado el motor con lo que dice la cola y corrige. El motor solo recibe una pista a la vez.
 *
 * Ciclo de una pista: reservada (RESERVED) → `engine.play` → el motor avisa `Started` → `queue.start` (PLAYING, consume los
 * votos) → `Ended` → `queue.finish` y arranca la siguiente sin esperar al tick. Si el motor falla, o no suena en
 * `startTimeoutMs`, `queue.fail`. Con [MAX_CONSECUTIVE_FAILURES] fallos seguidos se pausa y se avisa al administrador.
 *
 * Todo pasa bajo un único cerrojo: ticks, eventos del motor y órdenes del administrador.
 */
class PlaybackController(
    private val db: AppDatabase,
    private val queue: QueueService,
    private val settings: SettingsService,
    private val audit: AuditService,
    private val clock: Clock,
    private val events: EventBus,
    private val engine: PlayerEngine,
    private val tickMs: Long = 250,
) {
    private val mutex = Mutex()
    private var loaded: Long? = null // id de la entrada que tiene el motor
    private var confirmed = false // el motor ya avisó `Started`
    private var loadedAt = 0L
    private var notBefore = 0L
    private var lastReserveTry = 0L
    private var lastResumeTry = 0L
    private var interruptedSince: Long? = null
    private var lastTickErrorAt = 0L
    private var alert: String? = null

    private val _label = MutableStateFlow<String?>(null)

    /** "Título — Artista" de lo que suena, para la notificación y la pantalla del anfitrión. */
    val label: StateFlow<String?> = _label

    /** Arranca el bucle y la escucha del motor. Tras un reinicio, espera `resumeDelayMs` antes de volver a sonar. */
    fun start(scope: CoroutineScope): Job {
        holdOff()
        scope.launch { engine.events.collect { handle(it) } }
        return scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: Exception) {
                    val now = clock.nowMs()
                    if (now - lastTickErrorAt > 60_000) { // un fallo repetido no inunda el registro
                        lastTickErrorAt = now
                        runCatching { audit.record("system", "PLAYBACK_ERROR", details = e.message?.take(200)) }
                    }
                }
                delay(tickMs)
            }
        }
    }

    /** Nada arranca hasta pasado `resumeDelayMs` (reinicio del proceso: deja que el sistema y la red se asienten). */
    internal fun holdOff() { notBefore = clock.nowMs() + settings.current.resumeDelayMs }

    suspend fun tick() = mutex.withLock { step() }

    /** Tras una orden que cambia la cola (saltar, “ahora”): evita esperar al siguiente tick. Sin motor de audio no hace nada. */
    suspend fun sync() { if (engine !== NoPlayerEngine) tick() }

    suspend fun snapshot(admin: Boolean): PlaybackDto = mutex.withLock { build(admin) }

    // ---------------------------------------------------------------- órdenes del administrador

    suspend fun pause() = mutex.withLock {
        setDesired("PAUSED")
        val id = loaded
        if (id != null) {
            if (confirmed) engine.pause() else { engine.stop(); loaded = null } // pausar mientras carga: se vuelve a cargar al reanudar
        }
        audit.record("admin", "PLAYBACK_PAUSE")
        publish()
    }

    suspend fun resume() = mutex.withLock {
        alert = null
        notBefore = 0
        interruptedSince = null
        setDesired("PLAYING")
        if (loaded != null && confirmed) engine.resume()
        audit.record("admin", "PLAYBACK_RESUME")
        if (engine !== NoPlayerEngine) step()
        publish()
    }

    /** Detiene y descarta la canción actual (no se retoma). La siguiente queda reservada para cuando se reanude. */
    suspend fun stop() = mutex.withLock {
        setDesired("STOPPED")
        engine.stop()
        loaded = null
        confirmed = false
        queue.skipCurrent("ADMIN_STOP")
        audit.record("admin", "PLAYBACK_STOP")
        publish()
    }

    suspend fun skip() = mutex.withLock {
        queue.skipCurrent()
        if (engine !== NoPlayerEngine) step()
        publish()
    }

    // ---------------------------------------------------------------- eventos del motor

    suspend fun handle(e: PlayerEvent) = mutex.withLock {
        if (e.token != loaded) return@withLock // evento de una carga anterior
        val entry = db.queue().get(e.token)
        when (e) {
            is PlayerEvent.Started -> {
                if (confirmed) return@withLock
                if (!startOrDrop(entry)) return@withLock
                publish()
            }
            is PlayerEvent.Ended -> {
                if (!confirmed && !startOrDrop(entry)) return@withLock // terminó antes de avisar `Started`: se cuenta como sonada
                loaded = null
                confirmed = false
                if (db.queue().get(e.token)?.status == "PLAYING") queue.finish(e.token)
                lastReserveTry = 0 // al acabar una canción no hay espera: si algo se puede reservar, entra ya
                step() // la siguiente entra sin esperar al tick
                publish()
            }
            is PlayerEvent.Failed -> {
                loaded = null
                confirmed = false
                failed(e.token, e.message)
                step()
                publish()
            }
        }
    }

    // ---------------------------------------------------------------- interno (siempre con el cerrojo)

    private suspend fun step() {
        val now = clock.nowMs()
        val desired = desired()
        val s = settings.current

        // 1. ¿Lo que tiene el motor sigue siendo lo que quiere la cola?
        loaded?.let { id ->
            val e = db.queue().get(id)
            if (e == null || (e.status != "PLAYING" && !(e.status == "RESERVED" && !confirmed))) {
                engine.stop() // saltada, cancelada, retirada o sustituida por “ahora”
                loaded = null
                confirmed = false
                publish()
            } else if (!confirmed && now - loadedAt > s.startTimeoutMs) {
                engine.stop()
                loaded = null
                failed(id, "START_TIMEOUT")
                publish()
            }
        }

        if (desired != "PLAYING") return

        // 2. Interrumpido por el sistema (llamada, otra app con el foco): se reintenta cada resumeDelayMs.
        if (loaded != null && confirmed) {
            val pos = engine.position()
            if (pos != null && !pos.playWhenReady) {
                val since = interruptedSince ?: now.also { interruptedSince = it }
                if (now - since >= s.resumeDelayMs && now - lastResumeTry >= s.resumeDelayMs) { lastResumeTry = now; engine.resume() }
            } else interruptedSince = null
        } else interruptedSince = null

        // 3. Nada cargado: arrancar lo que diga la cola.
        if (loaded == null && now >= notBefore) {
            val next = db.queue().playing() ?: db.queue().reserved() ?: reserveIdle(now)
            if (next != null) load(next, now)
        }

        // 4. Poco antes del final se reserva la siguiente para que ya no cambie.
        val cur = db.queue().playing()
        if (cur != null && cur.id == loaded && confirmed && db.queue().reserved() == null) {
            val pos = engine.position()
            val total = pos?.durationMs?.takeIf { it > 0 } ?: db.tracks().get(cur.trackId)?.durationMs ?: 0
            if (pos != null && total - pos.positionMs <= s.reserveLeadMs) queue.reserveNext()
        }
    }

    /** Con la cola vacía se reintenta reservar de vez en cuando (p. ej. tras activar el autorrelleno). */
    private suspend fun reserveIdle(now: Long): QueueEntry? {
        if (now - lastReserveTry < IDLE_RESERVE_MS) return null
        lastReserveTry = now
        return queue.reserveNext()
    }

    private suspend fun load(entry: QueueEntry, now: Long) {
        val track = db.tracks().get(entry.trackId)
        val uri = track?.uri
        if (track == null || uri == null || !track.available) { failed(entry.id, "NO_URI"); publish(); return }
        try {
            engine.play(PlayItem(entry.id, uri, track.title, track.artist, track.album, track.durationMs))
            loaded = entry.id
            confirmed = false
            loadedAt = now
        } catch (ex: Exception) {
            failed(entry.id, ex.message ?: ex.javaClass.simpleName)
            publish()
        }
    }

    /** `Started`: RESERVED → PLAYING. Si la entrada ya no es válida, el motor se descarga. Devuelve si debe seguir sonando. */
    private suspend fun startOrDrop(entry: QueueEntry?): Boolean {
        try {
            when (entry?.status) {
                "RESERVED" -> queue.start(entry.id)
                "PLAYING" -> Unit
                else -> throw ApiError.conflict("NOT_ACTIVE", "La entrada ya no está activa")
            }
        } catch (_: ApiError) {
            engine.stop()
            loaded = null
            confirmed = false
            return false
        }
        confirmed = true
        return true
    }

    private suspend fun failed(entryId: Long, message: String) {
        val outcome = try {
            queue.fail(entryId, message)
        } catch (_: ApiError) {
            return // otra orden la había cerrado ya
        }
        if (outcome.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES && desired() == "PLAYING") {
            setDesired("PAUSED")
            alert = "La reproducción se ha pausado: ${outcome.consecutiveFailures} canciones seguidas han fallado"
            audit.record("system", "PLAYBACK_PAUSED_BY_FAILURES", details = "${outcome.consecutiveFailures} fallos seguidos")
            events.publish(Event("admin.status.updated", buildJsonObject { put("alert", alert!!) }, adminOnly = true))
        }
    }

    private suspend fun desired() = db.appState().get()?.playerDesiredState ?: "STOPPED"

    private suspend fun setDesired(state: String) = db.appState().setDesiredState(state)

    private suspend fun build(admin: Boolean): PlaybackDto {
        val desired = desired()
        val entry = loaded?.let { db.queue().get(it) } // solo se muestra lo que el motor tiene cargado
        val track = entry?.let { db.tracks().get(it.trackId) }
        val pos = if (entry != null) engine.position() else null
        val status = when {
            desired == "STOPPED" -> "STOPPED"
            desired == "PAUSED" -> "PAUSED"
            loaded == null -> "IDLE"
            !confirmed -> "LOADING"
            pos != null && !pos.playWhenReady -> "INTERRUPTED"
            else -> "PLAYING"
        }
        return PlaybackDto(
            status = status, desired = desired,
            track = track?.let { QueueTrack(it.id, it.title, it.artist, it.album, it.durationMs, it.releaseYearManual ?: it.releaseYear) },
            entryId = if (admin) entry?.id else null,
            positionMs = pos?.positionMs ?: 0,
            durationMs = pos?.durationMs?.takeIf { it > 0 } ?: track?.durationMs ?: 0,
            serverTime = clock.nowMs(),
            alert = if (admin) alert else null,
        )
    }

    private suspend fun publish() {
        val dto = build(admin = false)
        _label.value = dto.track?.takeIf { dto.status == "PLAYING" || dto.status == "PAUSED" || dto.status == "INTERRUPTED" }?.let { "${it.title} — ${it.artist}" }
        events.publish(Event("playback.updated", ApiJson.encodeToJsonElement(PlaybackDto.serializer(), dto)))
    }

    companion object {
        const val MAX_CONSECUTIVE_FAILURES = 5
        private const val IDLE_RESERVE_MS = 2_000L
    }
}
