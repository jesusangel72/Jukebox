package app.jukebox

import androidx.room.Room
import app.jukebox.errors.ApiError
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.configure
import app.jukebox.library.TrackQuery
import app.jukebox.settings.AppSettings
import app.jukebox.themes.RuleDto
import app.jukebox.themes.ThemeRequest
import app.jukebox.themes.Transition
import app.jukebox.voting.Candidate
import app.jukebox.voting.QueueOrdering
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

class QueueTest {
    private suspend fun VEnv.err(block: suspend () -> Any?): ApiError = assertFailsWith<ApiError> { block() }
    private suspend fun VEnv.pendingTitles() = app.queue.state().pending.filter { it.kind != "AUTOFILL" }.map { it.track.title }
    private suspend fun VEnv.entry(id: Long) = app.db.queue().get(id)!!

    // ------------------------------------------------------------ orden

    @Test
    fun `ranking determinista - mas votos primero, empate segun la regla configurada y por ultimo el id`() {
        val c = listOf(
            Candidate(trackId = 5, score = 2, oldestCastAt = 300, lastPlayedAt = null),
            Candidate(trackId = 3, score = 3, oldestCastAt = 900, lastPlayedAt = 10),
            Candidate(trackId = 4, score = 2, oldestCastAt = 100, lastPlayedAt = 500),
            Candidate(trackId = 2, score = 2, oldestCastAt = 100, lastPlayedAt = 500),
            Candidate(trackId = 1, score = 1, oldestCastAt = 1, lastPlayedAt = null),
        )
        assertEquals(listOf(3L, 2L, 4L, 5L, 1L), QueueOrdering.rank(c, "OLDEST_FIRST").map { it.trackId })
        // Con LEAST_RECENTLY_PLAYED las nunca sonadas van antes entre las empatadas; luego la espera; luego el id.
        assertEquals(listOf(3L, 5L, 2L, 4L, 1L), QueueOrdering.rank(c, "LEAST_RECENTLY_PLAYED").map { it.trackId })
        assertEquals(QueueOrdering.rank(c, "OLDEST_FIRST"), QueueOrdering.rank(c.reversed(), "OLDEST_FIRST"), "no depende del orden de entrada")
    }

    @Test
    fun `sin votos la cola muestra por adelantado 5 de autorrelleno, los votos pasan por delante y suena lo anunciado`() = runBlocking<Unit> {
        val v = venv(tracks = 12) { copy(artistRepeatCount = 0) }
        val empty = v.app.queue.state()
        assertEquals(List(5) { "AUTOFILL" }, empty.pending.map { it.kind })
        assertEquals(5, empty.pendingTotal)
        assertEquals(5, empty.pending.map { it.track.id }.toSet().size, "sin repetidas")
        assertEquals(listOf(1, 2, 3, 4, 5), empty.pending.map { it.position })
        assertTrue(empty.pending.none { it.track.title == "Tema 12" }, "la que suena no se anuncia")

        // Dos votos: pasan por delante y el autorrelleno completa hasta 5.
        v.vote(ip(1), "Tema 03"); v.vote(ip(2), "Tema 04")
        val mixed = v.app.queue.state()
        assertEquals(listOf("VOTED", "VOTED", "AUTOFILL", "AUTOFILL", "AUTOFILL"), mixed.pending.map { it.kind })

        // Lo anunciado como primera de autorrelleno es lo que suena cuando se acaban los votos.
        val announced = mixed.pending.first { it.kind == "AUTOFILL" }.track.title
        v.finishCurrent(); v.playNext(); v.finishCurrent(); v.playNext(); v.finishCurrent()
        val e = v.playNext()
        assertEquals("AUTOFILL", e.kind)
        assertEquals(announced, v.titleOf(e.trackId))

        // Sin autorrelleno no hay nada anunciado.
        v.app.settings.update(v.app.settings.current.copy(autofill = false))
        assertTrue(v.app.queue.state().pending.isEmpty())
    }

    @Test
    fun `la reservada cuenta como una de las 5 y un voto nuevo queda detras de ella`() = runBlocking<Unit> {
        val v = venv(tracks = 12) { copy(artistRepeatCount = 0) }
        val reserved = v.app.queue.reserveNext()!!
        val s = v.app.queue.state()
        assertEquals(reserved.trackId, v.app.db.tracks().getAll(listOf(reserved.trackId)).single().id)
        assertEquals("AUTOFILL", s.next!!.kind)
        assertEquals(4, s.pending.size)
        assertTrue(s.pending.none { it.track.id == reserved.trackId }, "la reservada no se repite en la lista")
        v.vote(ip(1), "Tema 03")
        val after = v.app.queue.state()
        assertEquals(reserved.trackId, v.app.db.tracks().getAll(listOf(reserved.trackId)).single().id)
        assertEquals(listOf("VOTED", "AUTOFILL", "AUTOFILL", "AUTOFILL"), after.pending.map { it.kind }) // 1 reservada + 4 = 5
    }

    @Test
    fun `con limite de artista la vista previa no repite artista y las 5 siguen siendo tantas como caben`() = runBlocking<Unit> {
        val v = venv(tracks = 12) { copy(artistRepeatCount = 3) }
        val artists = v.app.queue.state().pending.map { it.track.artist }
        assertEquals(artists.size, artists.toSet().size)
        assertTrue(artists.isNotEmpty())
    }

    @Test
    fun `las canciones suenan en el orden calculado - prioridad, votadas por ranking, al final y por ultimo autorrelleno`() = runBlocking<Unit> {
        val v = venv()
        v.app.queue.addAdmin(v.id("Tema 08"), "END", false)
        v.app.queue.addAdmin(v.id("Tema 09"), "PRIORITY", false)
        v.vote(ip(1), "Tema 01"); v.clock.advance(1_000)
        v.vote(ip(2), "Tema 02"); v.vote(ip(3), "Tema 02")
        // Antes de reservar, el estado público ya muestra el orden.
        assertEquals(listOf("Tema 09", "Tema 02", "Tema 01", "Tema 08"), v.pendingTitles())

        v.finishCurrent() // termina la que sonaba y empieza a consumirse la cola
        val played = mutableListOf<Pair<String, String>>()
        repeat(5) {
            val e = v.playNext()
            played += v.titleOf(e.trackId) to e.kind
            v.finishCurrent()
        }
        assertEquals(listOf("Tema 09" to "ADMIN", "Tema 02" to "VOTED", "Tema 01" to "VOTED", "Tema 08" to "ADMIN"), played.take(4))
        assertEquals("AUTOFILL", played[4].second, "sin nada pendiente suena el autorrelleno")
        assertEquals(2, v.app.db.queue().history(10).first { it.kind == "VOTED" && v.titleOf(it.trackId) == "Tema 02" }.voteCountAtStart)
    }

    @Test
    fun `las canciones manuales se distinguen de las votadas, no cuentan para el maximo y la marca se puede ocultar`() = runBlocking<Unit> {
        val v = venv(settings = { copy(maxPendingTracks = 1) })
        v.app.queue.addAdmin(v.id("Tema 05"), "END", false)
        v.app.queue.addAdmin(v.id("Tema 06"), "PRIORITY", false)
        v.vote(ip(1), "Tema 01")
        assertEquals("QUEUE_FULL", v.err { v.vote(ip(2), "Tema 02") }.code, "solo cuentan las pistas votadas")

        val publicState = v.app.queue.state()
        assertEquals(listOf("ADMIN", "VOTED", "ADMIN"), publicState.pending.filter { it.kind != "AUTOFILL" }.map { it.kind })
        assertNull(publicState.pending[0].entryId, "la vista pública no expone ids de entrada")
        val adminState = v.app.queue.state(admin = true)
        assertEquals("PRIORITY", adminState.pending[0].lane)
        assertTrue(adminState.pending[0].entryId != null)

        v.app.settings.update(v.app.settings.current.copy(showAdminBadge = false))
        assertEquals(listOf("VOTED", "VOTED", "VOTED"), v.app.queue.state().pending.filter { it.kind != "AUTOFILL" }.map { it.kind })
        assertEquals("ADMIN", v.app.queue.state(admin = true).pending[0].kind, "el administrador siempre ve la verdad")
    }

    // ------------------------------------------------------------ reproducción

    @Test
    fun `al empezar a sonar se consumen los votos, y solo una entrada puede estar sonando aunque haya carreras`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01", key = "a"); v.vote(ip(2), "Tema 01", key = "b")
        v.finishCurrent()
        val reserved = v.app.queue.reserveNext()!!
        assertEquals(reserved.id, v.app.queue.reserveNext()!!.id, "reservar dos veces no crea otra")

        val results = (1..10).map { async(Dispatchers.Default) { runCatching { v.app.queue.start(reserved.id) } } }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.mapNotNull { it.exceptionOrNull() }.all { it is ApiError && it.code in setOf("NOT_RESERVED", "ALREADY_PLAYING") })
        assertEquals(1, v.app.db.queue().inFlight().count { it.status == "PLAYING" })

        assertEquals("CONSUMED", v.app.db.votes().byKey(ip(1), "a")!!.status)
        assertEquals(0, v.app.db.votes().scores(v.session().id).size)
        assertEquals(2, v.app.db.queue().get(reserved.id)!!.voteCountAtStart)
        assertEquals("COOLDOWN_ACTIVE", v.err { v.vote(ip(1), "Tema 03") }.code, "consumir un voto no reembolsa el intervalo")
        v.clock.advance(TEN_MIN)
        v.vote(ip(1), "Tema 03")
    }

    @Test
    fun `los fallos de audio no bloquean la cola - se avanza, se desactiva la pista tras 2 y se cuenta la racha`() = runBlocking<Unit> {
        val v = venv(settings = { copy(autofill = false) })
        v.finishCurrent()
        assertNull(v.app.queue.reserveNext(), "sin nada pendiente ni autorrelleno no se inventa nada")

        var streak = 0
        for (t in listOf("Tema 01", "Tema 02", "Tema 03", "Tema 04", "Tema 05")) {
            v.app.queue.addAdmin(v.id(t), "END", false) // la cola vacía reserva al instante
            val playing = v.app.queue.start(v.app.db.queue().reserved()!!.id)
            streak = v.app.queue.fail(playing.id, "decoder error").consecutiveFailures
        }
        assertEquals(5, streak, "5 fallos seguidos: el controlador pasará a pausa")
        assertNull(v.app.db.queue().playing(), "tras un fallo no queda nada sonando ni bloqueado")

        // Dos fallos seguidos de la misma pista → no disponible, votos anulados con reembolso.
        v.vote(ip(7), "Tema 06", key = "x")
        v.app.queue.addAdmin(v.id("Tema 06"), "PRIORITY", false)
        v.app.queue.start(v.app.db.queue().reserved()!!.id).also { v.app.queue.fail(it.id, "e1") }
        v.app.queue.addAdmin(v.id("Tema 06"), "PRIORITY", false)
        val last = v.app.queue.start(v.app.db.queue().reserved()!!.id).let { v.app.queue.fail(it.id, "e2") }
        assertTrue(last.trackDisabled)
        val t6 = v.app.db.tracks().get(v.id("Tema 06"))!!
        assertEquals("PLAY_ERROR", t6.unavailableReason)
        assertTrue(!t6.available)
        assertEquals("CONSUMED", v.app.db.votes().byKey(ip(7), "x")!!.status)
        assertEquals("TRACK_UNAVAILABLE", v.err { v.app.queue.addAdmin(t6.id, "END", false) }.code)

        // Una reproducción correcta rompe la racha.
        v.app.queue.addAdmin(v.id("Tema 07"), "END", false)
        v.app.queue.finish(v.app.queue.start(v.app.db.queue().reserved()!!.id).id)
        v.app.queue.addAdmin(v.id("Tema 08"), "END", false)
        assertEquals(1, v.app.queue.fail(v.app.queue.start(v.app.db.queue().reserved()!!.id).id, "otra vez").consecutiveFailures)
    }

    @Test
    fun `acciones de administracion - ahora exige confirmacion, retirar solo las manuales, mover y saltar`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01")
        val reserved = v.app.queue.reserveNext()!! // votada Tema 01
        val playing0 = v.app.db.queue().playing()!!

        assertEquals("CONFIRMATION_REQUIRED", v.err { v.app.queue.addAdmin(v.id("Tema 02"), "NOW", false) }.code)
        assertEquals(playing0.id, v.app.db.queue().playing()!!.id, "sin confirmar no se toca nada")

        v.app.queue.addAdmin(v.id("Tema 02"), "NOW", true)
        assertEquals("ADMIN_PLAY_NOW", v.entry(playing0.id).endReason)
        assertEquals("SKIPPED", v.entry(reserved.id).status, "la reservada votada se cancela")
        assertEquals("ADMIN_PLAY_NOW", v.entry(reserved.id).endReason)
        assertEquals(1, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")), "sus votos siguen vigentes y se vuelve a reservar")
        assertEquals("Tema 02", v.titleOf(v.app.db.queue().playing()!!.trackId))
        assertEquals("Tema 01", v.titleOf(v.app.db.queue().reserved()!!.trackId), "se re-reserva la siguiente")

        // Retirar: las votadas no se retiran con esta acción.
        assertEquals("NOT_REMOVABLE", v.err { v.app.queue.removeAdmin(v.app.db.queue().reserved()!!.id) }.code)
        val a = v.app.queue.addAdmin(v.id("Tema 03"), "END", false)
        val b = v.app.queue.addAdmin(v.id("Tema 04"), "END", false)
        v.app.queue.move(b.id, "UP")
        assertEquals(listOf("Tema 04", "Tema 03"), v.pendingTitles())
        v.app.queue.move(b.id, "DOWN")
        assertEquals(listOf("Tema 03", "Tema 04"), v.pendingTitles())
        v.app.queue.removeAdmin(a.id)
        assertEquals(listOf("Tema 04"), v.pendingTitles())
        assertEquals("NOT_MOVABLE", v.err { v.app.queue.move(a.id, "UP") }.code)

        // Saltar: la actual pasa a SKIPPED y suena la reservada al reservarse la siguiente.
        val skipped = v.app.queue.skipCurrent()!!
        assertEquals("ADMIN_SKIP", v.entry(skipped.id).endReason)
        assertNull(v.app.db.queue().playing(), "el controlador arrancará la reservada")
        assertNotEquals(null, v.app.db.queue().reserved())
    }

    @Test
    fun `una votada que incumple la repeticion se salta sin perder sus votos y se reserva cuando ya puede sonar`() = runBlocking<Unit> {
        val v = venv()
        v.src.add("r/a.mp3", meta = meta("Rep Alfa", "Repetido")); v.src.add("r/b.mp3", meta = meta("Rep Beta", "Repetido"))
        v.app.scanNow(v.src)
        v.app.sessions.apply(null)

        v.vote(ip(1), "Rep Beta"); v.clock.advance(1_000)
        v.vote(ip(2), "Tema 01")
        v.app.queue.addAdmin(v.id("Rep Alfa"), "NOW", true) // suena un tema del mismo artista

        // “Ahora” cancela la reservada y se vuelve a reservar: Rep Beta tiene más espera, pero su artista acaba de sonar.
        val state = v.app.queue.state()
        assertEquals("Tema 01", state.next!!.track.title)
        assertEquals(listOf("Rep Beta"), state.pending.filter { it.kind != "AUTOFILL" }.map { it.track.title })
        assertEquals(listOf(true), state.pending.filter { it.kind != "AUTOFILL" }.map { it.delayed }, "la que no puede sonar ahora queda marcada")
        assertEquals(1, v.app.db.votes().scoreOf(v.session().id, v.id("Rep Beta")), "no pierde su voto")

        v.finishCurrent()
        v.app.queue.start(v.app.db.queue().reserved()!!.id) // suena Tema 01
        for (t in listOf("Tema 02", "Tema 03")) v.app.queue.addAdmin(v.id(t), "NOW", true)
        assertEquals("Rep Beta", v.titleOf(v.app.db.queue().reserved()!!.trackId), "con el artista fuera de la ventana ya puede sonar")
    }

    @Test
    fun `el autorrelleno elige lo menos reciente y se puede desactivar`() = runBlocking<Unit> {
        val v = venv(tracks = 4, busy = false)
        // Nada votado y nada sonando: autorrelleno, de la menos reciente (nunca sonadas por id) en adelante.
        val order = (1..4).map { val e = v.playNext(); v.finishCurrent(); v.titleOf(e.trackId) }
        assertEquals(listOf("Tema 01", "Tema 02", "Tema 03", "Tema 04"), order)
        v.app.settings.update(v.app.settings.current.copy(autofill = false))
        assertNull(v.app.queue.reserveNext())
    }

    // ------------------------------------------------------------ reinicio

    private fun fileDb(): Pair<java.io.File, () -> AppDatabase> {
        val f = Files.createTempFile("jukebox-queue", ".db").toFile().apply { deleteOnExit() }
        return f to { Room.databaseBuilder<AppDatabase>(f.absolutePath).configure() }
    }

    @Test
    fun `tras un reinicio no hay reproducciones simultaneas ni huérfanas y la cola se recupera de forma coherente`() = runBlocking<Unit> {
        val (_, open) = fileDb()
        val clock = FakeClock()
        val db1 = open()
        val app1 = newJukebox(clock = clock, db = db1).also { it.start() }
        app1.settings.update(AppSettings().copy(autofill = false))
        val v1 = populate(app1, clock, 12)
        app1.queue.addAdmin(v1.id("Tema 12"), "NOW", true)           // suena
        v1.vote(ip(1), "Tema 01"); v1.vote(ip(2), "Tema 01")
        val reservedVoted = app1.queue.reserveNext()!!                 // reservada (votada)
        val admin = app1.queue.addAdmin(v1.id("Tema 08"), "END", false) // pendiente manual
        val playing = app1.db.queue().playing()!!
        db1.close()

        // “Reinicio”: nuevo proceso sobre el mismo archivo.
        val db2 = open()
        val app2 = newJukebox(clock = clock, db = db2).also { it.start() }
        val v2 = VEnv(app2, clock, v1.src, v1.themeId)
        assertNull(app2.db.queue().playing(), "nada sigue sonando de la ejecución anterior")
        assertNull(app2.db.queue().reserved())
        assertEquals("RESTART", app2.db.queue().get(playing.id)!!.endReason)
        assertEquals("SKIPPED", app2.db.queue().get(reservedVoted.id)!!.status)
        assertEquals("PENDING", app2.db.queue().get(admin.id)!!.status, "las manuales se conservan")
        assertEquals(2, app2.db.votes().scoreOf(v2.session().id, v2.id("Tema 01")), "los votos siguen vigentes")

        // La cola se recalcula: la votada vuelve a ser la primera, y solo hay una reservada.
        val again = app2.queue.reserveNext()!!
        assertEquals("Tema 01", v2.titleOf(again.trackId))
        assertEquals(again.id, app2.queue.reserveNext()!!.id)
        app2.queue.start(again.id)
        assertEquals(1, app2.db.queue().inFlight().count { it.status == "PLAYING" })
        db2.close()

        // Con queuePersistence = CLEAR_ON_RESTART las manuales pendientes también se descartan.
        val db3 = open()
        val app3 = newJukebox(clock = clock, db = db3)
        app3.start()
        app3.settings.update(AppSettings().copy(queuePersistence = "CLEAR_ON_RESTART"))
        db3.close()
        val db4 = open()
        val app4 = newJukebox(clock = clock, db = db4).also { it.start() }
        assertEquals("SKIPPED", app4.db.queue().get(admin.id)!!.status)
        assertEquals("RESTART", app4.db.queue().get(admin.id)!!.endReason)
        db4.close()
    }

    // ------------------------------------------------------------ cambios de sesión y de catálogo

    private suspend fun VEnv.otherTheme() =
        app.themes.create(ThemeRequest("Otra ${System.nanoTime()}", rules = listOf(RuleDto("INCLUDE", "ALL_LIBRARY")))).id

    @Test
    fun `el cambio de tematica aplica la politica elegida a la cola`() = runBlocking<Unit> {
        val v = venv()
        val playing = v.app.db.queue().playing()!!
        v.app.queue.addAdmin(v.id("Tema 09"), "PRIORITY", false)
        v.app.queue.addAdmin(v.id("Tema 08"), "END", false)
        v.vote(ip(1), "Tema 01")
        val reservedAdmin = v.app.queue.reserveNext()!! // Tema 09 (prioridad manual)
        assertEquals("ADMIN", reservedAdmin.kind)
        val pending = v.app.db.queue().pendingAdmin(v.session().id).single()

        // KEEP + FINISH_CURRENT: la canción actual termina, las manuales pasan a la sesión nueva, los votos no.
        val s2 = v.activate(v.otherTheme(), Transition("FINISH_CURRENT", "KEEP"))
        assertEquals("PLAYING", v.entry(playing.id).status, "la canción que suena no se interrumpe")
        assertEquals(s2.id, v.entry(pending.id).musicSessionId)
        val reserved2 = v.app.db.queue().reserved()!!
        assertEquals(s2.id, reserved2.musicSessionId)
        assertEquals("Tema 09", v.titleOf(reserved2.trackId), "la manual reservada sigue y se reasigna")
        assertTrue(v.app.db.votes().activeOf(s2.id, ip(1)).isEmpty())
        assertNull(v.app.db.clients().get(ip(1))!!.lastVoteAt, "reembolso")

        // CLEAR + SKIP_NOW: se salta la actual, se descartan las manuales y se vuelve a reservar con la nueva sesión.
        val s3 = v.activate(v.otherTheme(), Transition("SKIP_NOW", "CLEAR"))
        assertEquals("SESSION_CHANGED", v.entry(playing.id).endReason)
        assertEquals("SESSION_CHANGED", v.entry(pending.id).endReason)
        assertEquals("SESSION_CHANGED", v.entry(reserved2.id).endReason)
        assertTrue(v.app.db.queue().pendingAdmin(s3.id).isEmpty())
        assertNull(v.app.db.queue().playing())
        assertEquals("AUTOFILL", v.app.db.queue().reserved()!!.kind)

        // Terminar la sesión limpia todo y no deja una reservada sin sesión.
        v.app.sessions.end(Transition("FINISH_CURRENT", "KEEP"))
        assertNull(v.app.db.queue().reserved())
        assertNull(v.app.queue.reserveNext())
    }

    @Test
    fun `una cancion que sale del catalogo en caliente anula votos y cancela la reserva sin interrumpir la que suena`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01", key = "c1"); v.clock.advance(1_000); v.vote(ip(2), "Tema 02", key = "c2")
        val reserved = v.app.queue.reserveNext()!!
        assertEquals("Tema 01", v.titleOf(reserved.trackId))
        val playing = v.app.db.queue().playing()!!

        // Se excluye la reservada y la que suena, y se aplica en la misma transacción.
        v.app.themes.setOverride(v.themeId, reserved.trackId, "EXCLUDE", false)
        v.app.themes.setOverride(v.themeId, playing.trackId, "EXCLUDE", true)

        assertEquals("PLAYING", v.entry(playing.id).status, "la que suena no se interrumpe")
        assertEquals("CATALOG_CHANGED", v.entry(reserved.id).endReason)
        assertEquals("Tema 02", v.titleOf(v.app.db.queue().reserved()!!.trackId), "se reserva la siguiente al instante")
        val gone = v.app.db.votes().byKey(ip(1), "c1")!!
        assertEquals("VOIDED", gone.status)
        assertEquals("TRACK_REMOVED_FROM_CATALOG", gone.closedReason)
        assertNull(v.app.db.clients().get(ip(1))!!.lastVoteAt)
        assertEquals("ACTIVE", v.app.db.votes().byKey(ip(2), "c2")!!.status)
        assertEquals("TRACK_NOT_VOTABLE", v.err { v.app.voting.cast(ip(5), reserved.trackId, null) }.code, "ya no se puede votar")
    }

    @Test
    fun `reparar una referencia conserva votos, cola y pertenencia al catalogo`() = runBlocking<Unit> {
        val v = venv()
        val old = v.id("Tema 05")
        // El archivo se vuelve a codificar: contenido distinto, mismos metadatos → “nueva + desaparecida”.
        v.src.remove("t/5.mp3")
        v.src.add("t/5b.mp3", seed = "otro-contenido", meta = meta("Tema 05", "Artista 5", "Álbum", 1985, "Rock", durationMs = 180_000))
        v.app.scanNow(v.src)
        v.app.sessions.apply(null)
        val fresh = v.app.tracks.search(TrackQuery(q = "Tema 05", available = true), 0, 5).items.single().id
        assertNotEquals(old, fresh)

        v.app.voting.cast(ip(1), fresh, "z1")
        v.app.queue.addAdmin(fresh, "END", false)
        v.app.tracks.relink(old, fresh)

        assertEquals(old, v.app.db.votes().activeOf(v.session().id, ip(1)).single().trackId)
        assertEquals(old, v.app.db.votes().byKey(ip(1), "z1")!!.trackId)
        assertEquals(old, v.app.db.queue().pendingAdmin(v.session().id).single().trackId)
        assertEquals("MY_VOTE", v.app.voting.catalog(ip(1), TrackQuery(q = "Tema 05"), 0, 5).items.single().voteState)
        assertNull(v.app.db.tracks().get(fresh))
        assertTrue(v.app.db.tracks().get(old)!!.available)
    }

    // ------------------------------------------------------------ configuración

    @Test
    fun `la configuracion se valida en el servidor, se audita y se conserva al reiniciar`() = runBlocking<Unit> {
        val (_, open) = fileDb()
        val db1 = open()
        val app1 = newJukebox(db = db1).also { it.start() }
        assertEquals(600_000, app1.settings.current.voteIntervalMs)
        for (bad in listOf(
            AppSettings(voteIntervalMs = -1), AppSettings(voteIntervalMs = 86_400_001), AppSettings(maxPendingTracks = 0),
            AppSettings(tieBreak = "AZAR"), AppSettings(publicFilterCategories = listOf("NOPE")), AppSettings(queuePersistence = "NUNCA"),
        )) assertEquals("VALIDATION_ERROR", assertFailsWith<ApiError> { app1.settings.update(bad) }.code)
        assertEquals(AppSettings(), app1.settings.current, "una configuración rechazada no cambia nada")

        app1.settings.update(AppSettings(voteIntervalMs = 120_000, tieBreak = "LEAST_RECENTLY_PLAYED", showScores = false, minCatalogSize = 3))
        assertTrue(app1.audit.page(0, 10).first.any { it.action == "SETTINGS_UPDATED" && "voteIntervalMs" in it.details.orEmpty() })
        db1.close()

        val app2 = newJukebox(db = open()).also { it.start() }
        assertEquals(120_000, app2.settings.current.voteIntervalMs)
        assertEquals("LEAST_RECENTLY_PLAYED", app2.settings.current.tieBreak)
        assertEquals(false, app2.settings.current.showScores)
    }
}
