package app.jukebox

import app.jukebox.library.PatchTrack
import app.jukebox.playback.PlayItem
import app.jukebox.playback.PlaybackController
import app.jukebox.playback.PlayerEngine
import app.jukebox.playback.PlayerEvent
import app.jukebox.playback.PlayerPosition
import app.jukebox.queue.QueueState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking

/** Motor de audio manual: registra las órdenes y deja que la prueba decida qué “oye” el controlador. */
class FakePlayerEngine : PlayerEngine {
    override val events: SharedFlow<PlayerEvent> = MutableSharedFlow(extraBufferCapacity = 16)
    val calls = mutableListOf<String>()
    var item: PlayItem? = null
    var positionMs = 0L
    var durationMs = 180_000L
    var playWhenReady = true
    var failOnPlay: String? = null

    override suspend fun play(item: PlayItem) {
        failOnPlay?.let { throw java.io.IOException(it) }
        calls += "play:${item.token}"
        this.item = item
        positionMs = 0
        playWhenReady = true
    }

    override suspend fun pause() { calls += "pause"; playWhenReady = false }
    override suspend fun resume() { calls += "resume"; playWhenReady = true }
    override suspend fun stop() { calls += "stop"; item = null }
    override suspend fun position() = item?.let { PlayerPosition(positionMs, durationMs, playWhenReady) }
}

class PEnv(val v: VEnv, val engine: FakePlayerEngine, val c: PlaybackController) {
    val app get() = v.app
    val clock get() = v.clock
    suspend fun entry(id: Long) = app.db.queue().get(id)!!
    suspend fun playingTitle() = app.db.queue().playing()?.let { v.titleOf(it.trackId) }
    suspend fun reservedTitle() = app.db.queue().reserved()?.let { v.titleOf(it.trackId) }
    suspend fun queue(): QueueState = app.queue.state()

    /** Id de la entrada que el controlador acaba de cargar en el motor. */
    fun token() = engine.item!!.token

    /** tick + el motor avisa que suena. */
    suspend fun startLoaded(): Long { c.tick(); return token().also { c.handle(PlayerEvent.Started(it)) } }
}

suspend fun penv(tracks: Int = 6, settings: app.jukebox.settings.AppSettings.() -> app.jukebox.settings.AppSettings = { this }): PEnv {
    val v = venv(tracks, busy = false) { copy(autofill = false, reserveLeadMs = 15_000, startTimeoutMs = 10_000, resumeDelayMs = 3_000).settings() }
    val engine = FakePlayerEngine()
    return PEnv(v, engine, PlaybackController(v.app.db, v.app.queue, v.app.settings, v.app.audit, v.clock, v.app.events, engine))
}

class PlaybackTest {
    @Test
    fun `una votada se carga, solo suena cuando el motor avisa y al terminar entra la siguiente sin esperar`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.v.vote(ip(2), "Tema 02")

        p.c.tick()
        assertEquals(1, p.engine.calls.size)
        assertEquals("RESERVED", p.entry(p.token()).status) // cargando: aún no cuenta como sonando
        assertNull(p.queue().current)
        p.c.tick()
        assertEquals(1, p.engine.calls.size, "no se carga dos veces")

        p.c.handle(PlayerEvent.Started(p.token()))
        assertEquals("Tema 01", p.playingTitle())
        assertEquals("Tema 01", p.queue().current!!.track.title)
        assertEquals(PlayerPosition(0, 180_000, true), p.engine.position())

        val first = p.token()
        p.c.handle(PlayerEvent.Ended(first)) // la siguiente arranca en el mismo instante, sin tick
        assertEquals("PLAYED", p.entry(first).status)
        assertEquals(listOf("play:$first", "play:${p.token()}"), p.engine.calls)
        assertEquals("Tema 02", p.v.titleOf(p.entry(p.token()).trackId))
    }

    @Test
    fun `la siguiente se reserva solo dentro de reserveLeadMs del final`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.startLoaded()
        p.v.vote(ip(2), "Tema 02")
        assertNull(p.reservedTitle())

        p.engine.positionMs = 100_000 // quedan 80 s
        p.c.tick()
        assertNull(p.reservedTitle())
        p.engine.positionMs = 164_000 // quedan 16 s
        p.c.tick()
        assertNull(p.reservedTitle())
        p.engine.positionMs = 166_000 // quedan 14 s
        p.c.tick()
        assertEquals("Tema 02", p.reservedTitle())
        p.v.vote(ip(3), "Tema 03") // una vez reservada, no cambia aunque lleguen votos
        p.v.vote(ip(4), "Tema 03")
        p.c.tick()
        assertEquals("Tema 02", p.reservedTitle())
    }

    @Test
    fun `si el motor falla se avanza al instante y dos fallos seguidos de la misma pista la dan por no disponible`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.c.tick()
        val first = p.token()
        p.c.handle(PlayerEvent.Failed(first, "decoder"))
        assertEquals("FAILED", p.entry(first).status)
        assertEquals("decoder", p.entry(first).error)
        assertEquals(2, p.engine.calls.size, "reintenta de inmediato: sus votos siguen vigentes") // vuelve a salir como reservada

        p.c.handle(PlayerEvent.Failed(p.token(), "decoder"))
        val track = p.app.db.tracks().get(p.entry(first).trackId)!!
        assertTrue(!track.available)
        assertEquals("PLAY_ERROR", track.unavailableReason)
        assertEquals(2, p.engine.calls.size, "ya no se vuelve a intentar")
    }

    @Test
    fun `cinco fallos seguidos pausan la reproduccion con aviso y reanudar la retoma`() = runBlocking {
        val p = penv(tracks = 8)
        for (i in 1..6) p.v.vote(ip(i), "Tema 0$i")
        p.c.tick()
        repeat(5) { p.c.handle(PlayerEvent.Failed(p.token(), "boom")) }

        val s = p.c.snapshot(admin = true)
        assertEquals("PAUSED", s.status)
        assertTrue(s.alert!!.contains("5"))
        assertNull(p.c.snapshot(admin = false).alert, "el aviso es solo del administrador")
        val plays = p.engine.calls.size
        p.c.tick()
        assertEquals(plays, p.engine.calls.size, "en pausa no se carga nada más")

        p.c.resume()
        assertEquals(plays + 1, p.engine.calls.size)
        assertNull(p.c.snapshot(admin = true).alert)
    }

    @Test
    fun `si el motor no suena a tiempo la entrada falla y se pasa a la siguiente`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.v.vote(ip(2), "Tema 02")
        p.c.tick()
        val first = p.token()

        p.clock.advance(9_000)
        p.c.tick()
        assertEquals("RESERVED", p.entry(first).status)
        p.clock.advance(2_000)
        p.c.tick()
        assertEquals("FAILED", p.entry(first).status)
        assertEquals("START_TIMEOUT", p.entry(first).error)
        assertTrue(p.engine.calls.contains("stop"))
        assertTrue(p.token() != first, "se carga otra entrada (sus votos seguían vigentes, así que vuelve a intentarlo)")
    }

    @Test
    fun `un error al cargar la pista cuenta como fallo`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.engine.failOnPlay = "no se puede abrir"
        p.c.tick()
        val failed = p.app.db.queue().history(5).first()
        assertEquals("FAILED", failed.status)
        assertEquals("no se puede abrir", failed.error)
    }

    @Test
    fun `pausar y reanudar no tocan la cola, y pausar mientras carga recarga al reanudar`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        val id = p.startLoaded()

        p.c.pause()
        assertEquals("PLAYING", p.entry(id).status) // la cola sigue creyendo que suena: no se reserva ni se cuenta fin
        assertEquals("PAUSED", p.c.snapshot(false).status)
        p.engine.positionMs = 179_000
        p.c.tick()
        assertNull(p.reservedTitle(), "en pausa no se reserva")
        p.c.resume()
        assertEquals(listOf("play:$id", "pause", "resume"), p.engine.calls)
        assertEquals("PLAYING", p.c.snapshot(false).status)

        // Pausar mientras carga: el motor se descarga y al reanudar se carga de nuevo.
        p.v.vote(ip(2), "Tema 02")
        p.c.skip()
        val loading = p.token()
        assertEquals("LOADING", p.c.snapshot(false).status)
        p.c.pause()
        assertEquals("RESERVED", p.entry(loading).status)
        assertNull(p.engine.item)
        p.c.resume()
        assertEquals(loading, p.token())
    }

    @Test
    fun `detener descarta la actual, deja la siguiente reservada y reanudar la arranca`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.v.vote(ip(2), "Tema 02")
        val id = p.startLoaded()
        p.engine.positionMs = 170_000
        p.c.tick() // Tema 02 reservada
        assertEquals("Tema 02", p.reservedTitle())

        p.c.stop()
        assertEquals("SKIPPED", p.entry(id).status)
        assertEquals("ADMIN_STOP", p.entry(id).endReason)
        assertEquals("STOPPED", p.c.snapshot(false).status)
        assertNull(p.engine.item)
        val calls = p.engine.calls.size
        p.c.tick()
        assertEquals(calls, p.engine.calls.size)
        assertEquals("Tema 02", p.reservedTitle())

        p.c.resume()
        assertEquals("Tema 02", p.v.titleOf(p.entry(p.token()).trackId))
    }

    @Test
    fun `saltar y reproducir ahora cambian lo que suena sin esperar al tick`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.v.vote(ip(2), "Tema 02")
        val first = p.startLoaded()
        p.engine.positionMs = 170_000
        p.c.tick()

        p.c.skip()
        assertEquals("SKIPPED", p.entry(first).status)
        val second = p.token()
        assertEquals("Tema 02", p.v.titleOf(p.entry(second).trackId))
        p.c.handle(PlayerEvent.Started(second))

        p.app.queue.addAdmin(p.v.id("Tema 05"), "NOW", true)
        p.c.sync()
        assertEquals("SKIPPED", p.entry(second).status)
        assertEquals("ADMIN_PLAY_NOW", p.entry(second).endReason)
        val now = p.token()
        assertEquals("Tema 05", p.v.titleOf(p.entry(now).trackId))
        assertEquals("PLAYING", p.entry(now).status) // “ahora” ya nace sonando; el motor solo la carga
        p.c.handle(PlayerEvent.Started(now))
        assertEquals("PLAYING", p.entry(now).status)
    }

    @Test
    fun `una entrada cancelada mientras carga se descarta y los eventos de cargas anteriores se ignoran`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.c.tick()
        val id = p.token()

        p.app.tracks.patch(p.app.db.queue().get(id)!!.trackId, PatchTrack(blocked = true, blockReason = "e2e")) // la reservada se cancela
        p.c.tick()
        assertNull(p.engine.item)
        p.c.handle(PlayerEvent.Started(id)) // llega tarde: nada que hacer
        assertNull(p.app.db.queue().playing())
        p.c.handle(PlayerEvent.Started(9_999))
        assertNull(p.app.db.queue().playing())
    }

    @Test
    fun `tras reiniciar el proceso nada suena de golpe, se espera resumeDelayMs y la actual huerfana se descarta`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.v.vote(ip(2), "Tema 02")
        val id = p.startLoaded()

        // “Reinicio”: otro controlador, otro motor, mismo almacén.
        p.app.queue.recover()
        val engine2 = FakePlayerEngine()
        val c2 = PlaybackController(p.app.db, p.app.queue, p.app.settings, p.app.audit, p.clock, p.app.events, engine2)
        c2.holdOff()
        assertEquals("SKIPPED", p.entry(id).status)
        assertEquals("RESTART", p.entry(id).endReason)
        c2.tick()
        assertTrue(engine2.calls.isEmpty())
        p.clock.advance(3_000)
        c2.tick()
        assertEquals(1, engine2.calls.size)
        assertEquals("Tema 02", p.v.titleOf(p.entry(engine2.item!!.token).trackId)) // sus votos se conservaron
    }

    @Test
    fun `si el sistema interrumpe el audio se reintenta pasado resumeDelayMs`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.startLoaded()

        p.engine.playWhenReady = false // llamada o foco perdido
        p.c.tick()
        assertEquals("INTERRUPTED", p.c.snapshot(false).status)
        assertTrue("resume" !in p.engine.calls)
        p.clock.advance(3_000)
        p.c.tick()
        assertEquals(1, p.engine.calls.count { it == "resume" })
        p.c.tick()
        assertEquals(1, p.engine.calls.count { it == "resume" })
        assertEquals("PLAYING", p.c.snapshot(false).status)
    }

    @Test
    fun `activar una sesion con el reproductor parado lo pone a sonar, pero una pausa explicita se respeta`() = runBlocking {
        val p = penv()
        assertEquals("PLAYING", p.c.snapshot(false).desired)
        p.c.pause()
        p.v.activate()
        assertEquals("PAUSED", p.c.snapshot(false).desired)
        p.c.stop()
        p.v.activate()
        assertEquals("PLAYING", p.c.snapshot(false).desired)
    }

    @Test
    fun `la instantanea publica no expone ids ni avisos y lleva posicion y duracion`() = runBlocking {
        val p = penv()
        p.v.vote(ip(1), "Tema 01")
        p.startLoaded()
        p.engine.positionMs = 42_000
        val pub = p.c.snapshot(admin = false)
        assertEquals("PLAYING", pub.status)
        assertEquals("Tema 01", pub.track!!.title)
        assertEquals(42_000, pub.positionMs)
        assertEquals(180_000, pub.durationMs)
        assertNull(pub.entryId)
        assertNotNull(p.c.snapshot(admin = true).entryId)
        assertEquals("Tema 01 — Artista 1", p.c.label.value.also { p.c.pause(); p.c.resume() })
    }
}
