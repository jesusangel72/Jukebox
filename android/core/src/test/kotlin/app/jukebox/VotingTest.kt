package app.jukebox

import app.jukebox.errors.ApiError
import app.jukebox.library.PatchTrack
import app.jukebox.library.TrackQuery
import app.jukebox.themes.RuleDto
import app.jukebox.themes.ThemeRequest
import app.jukebox.themes.Transition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.jukebox.voting.MyVoteInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VotingTest {
    private suspend fun VEnv.err(block: suspend () -> Any?): ApiError = assertFailsWith<ApiError> { block() }

    private suspend fun VEnv.activeVotes() = app.db.votes().scores(session().id).sumOf { it.score }

    @Test
    fun `una IP no puede votar dos veces dentro del intervalo y puede al cumplirse exactamente`() = runBlocking<Unit> {
        val v = venv()
        val first = v.vote(ip(1), "Tema 01", key = "k1")
        assertEquals(TEN_MIN, first.cooldown.remainingMs)

        v.clock.advance(1_000)
        val e = v.err { v.vote(ip(1), "Tema 02") }
        assertEquals("COOLDOWN_ACTIVE", e.code)
        assertEquals(429, e.status)
        assertEquals(TEN_MIN - 1_000, e.retryAfterMs, "el tiempo restante exacto")
        assertEquals(1, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")), "el voto rechazado no cambia nada")

        v.clock.advance(TEN_MIN - 1_000) // justo el límite
        val second = v.vote(ip(1), "Tema 02", key = "k2")
        assertEquals(TEN_MIN, second.cooldown.remainingMs)
        assertEquals(1, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")), "el voto anterior sigue vigente: los votos se acumulan")
        assertEquals(1, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 02")))
        assertEquals("ACTIVE", v.app.db.votes().byKey(ip(1), "k1")!!.status)
        assertEquals("ACTIVE", v.app.db.votes().byKey(ip(1), "k2")!!.status)
        assertEquals(2, v.activeVotes(), "un cliente puede tener varios votos vigentes")
    }

    @Test
    fun `los votos de un cliente se acumulan, tambien en la misma pista, y pesan en el orden de la cola`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01")
        v.clock.advance(TEN_MIN); v.vote(ip(1), "Tema 01") // la misma otra vez: ya no se rechaza ni se sustituye
        assertEquals(2, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")))
        v.vote(ip(2), "Tema 02"); v.vote(ip(3), "Tema 03")
        // Dos votos de una sola persona superan a un voto de otras dos.
        assertEquals(listOf("Tema 01", "Tema 02", "Tema 03"), v.app.queue.state().pending.filter { it.kind != "AUTOFILL" }.map { it.track.title })
        assertEquals(2, v.app.queue.state().pending.first().score)

        val me = v.app.voting.clientSession(ip(1)).client.votes
        assertEquals(listOf(MyVoteInfo(v.id("Tema 01"), 2)), me)
        assertEquals(2, v.app.voting.catalog(ip(1), TrackQuery(q = "Tema 01"), 0, 5).items.single().myVotes)

        // Cuando suena, se consumen todos los votos de esa pista (los de cada persona) y los demás siguen.
        v.finishCurrent(); v.playNext()
        assertEquals("Tema 01", v.titleOf(v.app.db.queue().playing()!!.trackId))
        assertEquals(2, v.app.db.queue().playing()!!.voteCountAtStart)
        assertEquals(0, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")))
        assertEquals(2, v.activeVotes())
    }

    @Test
    fun `anular un voto solo reembolsa el intervalo si era el ultimo que emitio el cliente`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01"); v.clock.advance(TEN_MIN)
        v.vote(ip(1), "Tema 02") // último voto del cliente
        v.app.tracks.patch(v.id("Tema 01"), PatchTrack(blocked = true, blockReason = "x")) // se anula el antiguo
        assertEquals("COOLDOWN_ACTIVE", v.err { v.vote(ip(1), "Tema 03") }.code, "el voto anulado no era el último: sin reembolso")
        v.app.tracks.patch(v.id("Tema 02"), PatchTrack(blocked = true, blockReason = "x")) // se anula el último
        v.vote(ip(1), "Tema 03") // reembolsado
    }

    @Test
    fun `peticiones concurrentes no eluden el intervalo - 200 del mismo cliente aceptan solo 1`() = runBlocking<Unit> {
        val v = venv()
        val ids = (1..11).map { v.id("Tema %02d".format(it)) }
        val results = (0 until 200).map { n -> async(Dispatchers.Default) { runCatching { v.app.voting.cast(ip(1), ids[n % ids.size], null) } } }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        results.mapNotNull { it.exceptionOrNull() }.forEach {
            assertTrue(it is ApiError && it.code == "COOLDOWN_ACTIVE", it.toString())
        }
        assertEquals(1, v.activeVotes())
    }

    @Test
    fun `40 clientes votando a la vez con 5 intentos cada uno - exactamente 40 votos y ninguna carrera`() = runBlocking<Unit> {
        val v = venv()
        val ids = (1..11).map { v.id("Tema %02d".format(it)) }
        val results = (0 until 200).map { n ->
            async(Dispatchers.Default) { runCatching { v.app.voting.cast(ip(1 + n % 40), ids[n % ids.size], null) } }
        }.awaitAll()
        assertEquals(40, results.count { it.isSuccess }, results.mapNotNull { it.exceptionOrNull() }.groupBy { (it as? ApiError)?.code }.mapValues { it.value.size }.toString())
        assertEquals(40, v.activeVotes())
        (1..40).forEach { assertEquals(1, v.app.db.votes().activeOf(v.session().id, ip(it)).size) }
    }

    @Test
    fun `no se puede votar fuera del catalogo, una pista inexistente ni una no disponible`() = runBlocking<Unit> {
        val v = venv()
        // Una pista que existe pero no está en el catálogo de la sesión.
        v.src.add("t/extra.mp3", meta = meta("Fuera del catálogo", "Otro"))
        v.app.scanNow(v.src)
        val extra = v.id("Fuera del catalogo")
        assertEquals("TRACK_NOT_VOTABLE", v.err { v.app.voting.cast(ip(1), extra, null) }.code)
        assertEquals("TRACK_NOT_VOTABLE", v.err { v.app.voting.cast(ip(1), 99_999, null) }.code, "indistinguible de una pista inexistente")

        // Una pista del catálogo que se bloquea.
        val t = v.id("Tema 03")
        v.app.tracks.patch(t, PatchTrack(blocked = true))
        assertEquals("TRACK_UNAVAILABLE", v.err { v.app.voting.cast(ip(1), t, null) }.code)
        assertNull(v.app.db.clients().get(ip(1))?.lastVoteAt, "los rechazos no consumen el intervalo")

        // Sin sesión no hay votación.
        v.app.sessions.end(Transition())
        assertEquals("SESSION_INACTIVE", v.err { v.vote(ip(1), "Tema 04") }.code)
    }

    @Test
    fun `votar la misma pista otra vez la acumula y la clave de idempotencia evita duplicados`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01", key = "a")
        v.clock.advance(TEN_MIN)
        val ok = v.vote(ip(1), "Tema 01") // la misma pista: se acumula
        assertEquals(TEN_MIN, ok.cooldown.remainingMs)
        assertEquals(2, ok.score)

        // Reintento de red con la misma clave: se devuelve el resultado original, sin votar otra vez ni chocar con el cooldown.
        val again = v.vote(ip(1), "Tema 01", key = "a")
        assertTrue(again.replayed)
        assertEquals(v.id("Tema 01"), again.trackId)
        assertEquals(2, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 01")), "el reintento no añade un tercer voto")
        assertEquals("VALIDATION_ERROR", v.err { v.app.voting.cast(ip(1), 1, "x".repeat(65)) }.code)
    }

    @Test
    fun `la retirada de una cancion anula sus votos, reembolsa el intervalo y actualiza la puntuacion de forma coherente`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01", key = "r1"); v.vote(ip(2), "Tema 01", key = "r2"); v.vote(ip(3), "Tema 01", key = "r3")
        v.vote(ip(4), "Tema 02", key = "r4")
        assertEquals(3, v.app.queue.state().pending.first().score)
        assertEquals("Tema 01", v.app.queue.state().pending.first().track.title)

        v.app.tracks.patch(v.id("Tema 01"), PatchTrack(blocked = true, blockReason = "ruido"))
        val state = v.app.queue.state()
        assertEquals(listOf("Tema 02"), state.pending.filter { it.kind != "AUTOFILL" }.map { it.track.title }, "desaparece de la cola al desaparecer sus votos")
        assertEquals(1, v.activeVotes())
        listOf("r1", "r2", "r3").forEach {
            val vote = v.app.db.votes().byKey(ip(it.last().digitToInt()), it)!!
            assertEquals("VOIDED", vote.status)
            assertEquals("TRACK_BLOCKED", vote.closedReason)
        }
        // Reembolso: los tres pueden votar de nuevo ya; el cuarto, que no perdió su voto, no.
        v.vote(ip(1), "Tema 05")
        assertEquals("COOLDOWN_ACTIVE", v.err { v.vote(ip(4), "Tema 05") }.code)

        // Un archivo que desaparece en un escaneo hace lo mismo.
        v.vote(ip(6), "Tema 06")
        v.src.remove("t/6.mp3")
        v.app.scanNow(v.src)
        assertEquals(0, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 06")))
        assertNull(v.app.db.clients().get(ip(6))!!.lastVoteAt)
    }

    @Test
    fun `reglas de repeticion y cola llena - mismos codigos estables`() = runBlocking<Unit> {
        val v = venv(settings = { copy(maxPendingTracks = 2, artistRepeatCount = 0) })
        // Cola llena: 2 pistas pendientes. Votar una ya pendiente siempre es posible.
        v.vote(ip(1), "Tema 01"); v.vote(ip(2), "Tema 02")
        assertEquals("QUEUE_FULL", v.err { v.vote(ip(3), "Tema 03") }.code)
        assertEquals(409, v.err { v.vote(ip(3), "Tema 03") }.status)
        v.vote(ip(3), "Tema 01")

        // Sonando / siguiente.
        val current = v.app.db.queue().playing()!!
        assertEquals("TRACK_LOCKED", v.err { v.app.voting.cast(ip(9), current.trackId, null) }.code)
        v.app.queue.finish(current.id)
        v.app.queue.start(v.app.queue.reserveNext()!!.id) // Tema 01 (2 votos) pasa a sonar
        val next = v.app.queue.reserveNext()!! // Tema 02 reservada
        val locked = v.err { v.app.voting.cast(ip(9), next.trackId, null) }
        assertEquals("TRACK_LOCKED", locked.code)
        assertEquals("NEXT", locked.details!!["reason"]!!.jsonPrimitive.content)

        // Ha sonado hace poco (60 min por defecto) y pasado ese tiempo ya se puede.
        val played = v.id("Tema 12")
        val e = v.err { v.app.voting.cast(ip(9), played, null) }
        assertEquals("TRACK_RECENTLY_PLAYED", e.code)
        assertTrue(e.retryAfterMs!! in 1..60 * 60_000L)
        v.clock.advance(61 * 60_000L)
        v.app.voting.cast(ip(9), played, null)
    }

    @Test
    fun `mismo artista entre los ultimos reproducidos - rechazado hasta que suenen otros`() = runBlocking<Unit> {
        val v = venv()
        v.src.add("r/a.mp3", meta = meta("Rep Alfa", "Repetido")); v.src.add("r/b.mp3", meta = meta("Rep Beta", "Repetido"))
        v.app.scanNow(v.src)
        v.app.sessions.apply(null) // la sesión incorpora las pistas nuevas (ALL_LIBRARY)

        v.app.queue.addAdmin(v.id("Rep Alfa"), "NOW", true)
        assertEquals("ARTIST_RECENTLY_PLAYED", v.err { v.vote(ip(1), "Rep Beta") }.code)
        // Suenan 3 pistas de otros artistas: el artista sale de la ventana (artistRepeatCount = 3).
        for (t in listOf("Tema 01", "Tema 02", "Tema 03")) v.app.queue.addAdmin(v.id(t), "NOW", true)
        assertEquals(3, v.app.settings.current.artistRepeatCount)
        v.vote(ip(1), "Rep Beta")
    }

    @Test
    fun `el cooldown vale 0 cuando el intervalo se desactiva`() = runBlocking<Unit> {
        val v = venv(settings = { copy(voteIntervalMs = 0) })
        v.vote(ip(1), "Tema 01")
        v.vote(ip(1), "Tema 02")
        v.vote(ip(1), "Tema 02")
        assertEquals(3, v.activeVotes(), "sin intervalo los votos se acumulan, no se sustituyen")
        assertEquals(2, v.app.db.votes().scoreOf(v.session().id, v.id("Tema 02")))
    }

    @Test
    fun `cambiar o terminar la sesion anula los votos con reembolso y no se transfieren a la nueva`() = runBlocking<Unit> {
        val v = venv()
        v.vote(ip(1), "Tema 01", key = "s1"); v.vote(ip(2), "Tema 02", key = "s2")
        val old = v.session().id
        val other = v.app.themes.create(ThemeRequest("Otra", rules = listOf(RuleDto("INCLUDE", "ALL_LIBRARY")))).id
        val s2 = v.activate(other)
        assertEquals(0, v.app.db.votes().scores(s2.id).size, "los votos nunca pasan a la sesión nueva")
        assertEquals(0, v.app.db.votes().scores(old).size)
        assertEquals("VOIDED", v.app.db.votes().byKey(ip(1), "s1")!!.status)
        assertEquals("SESSION_ENDED", v.app.db.votes().byKey(ip(1), "s1")!!.closedReason)
        v.vote(ip(1), "Tema 03") // reembolsado: puede votar en la nueva temática enseguida
    }

    @Test
    fun `el catalogo muestra para cada pista el mismo estado que decide el voto`() = runBlocking<Unit> {
        val v = venv(settings = { copy(autofill = false) })
        v.app.queue.finish(v.app.db.queue().playing()!!.id) // Tema 12 acaba de sonar
        v.app.queue.addAdmin(v.id("Tema 10"), "NOW", true) // Tema 10 suena
        v.vote(ip(3), "Tema 02"); v.clock.advance(1_000); v.vote(ip(1), "Tema 01")
        v.app.queue.reserveNext() // Tema 02 (más antiguo en el empate) queda como siguiente
        v.vote(ip(4), "Tema 05")

        val items = v.app.voting.catalog(ip(1), TrackQuery(), 0, 50).items.associateBy { it.title }
        assertEquals(12, items.size)
        assertEquals("CURRENT", items.getValue("Tema 10").voteState)
        assertEquals("NEXT", items.getValue("Tema 02").voteState)
        assertEquals("RECENTLY_PLAYED", items.getValue("Tema 12").voteState)
        assertEquals("MY_VOTE", items.getValue("Tema 01").voteState)
        assertEquals("QUEUED", items.getValue("Tema 05").voteState)
        assertEquals("VOTABLE", items.getValue("Tema 03").voteState)
        assertEquals(1, items.getValue("Tema 05").score)

        assertEquals(1, items.getValue("Tema 01").myVotes)
        // MY_VOTE es informativo: ya no impide votar (el intervalo sí, pero eso no depende de la pista).
        val expectedError = mapOf("CURRENT" to "TRACK_LOCKED", "NEXT" to "TRACK_LOCKED", "RECENTLY_PLAYED" to "TRACK_RECENTLY_PLAYED")
        for ((title, code) in listOf("Tema 10", "Tema 02", "Tema 12").map { it to expectedError.getValue(items.getValue(it).voteState) }) {
            assertEquals(code, v.err { v.vote(ip(1), title) }.code, title)
        }
        v.vote(ip(5), "Tema 03"); v.vote(ip(6), "Tema 05") // VOTABLE y QUEUED sí se aceptan
        // Filtros del catálogo: solo lo que pertenece a la sesión y es reproducible.
        v.app.tracks.patch(v.id("Tema 07"), PatchTrack(blocked = true))
        assertEquals(0, v.app.voting.catalog(ip(1), TrackQuery(q = "tema 07"), 0, 50).items.size)
        assertEquals(1, v.app.voting.catalog(ip(1), TrackQuery(q = "TEMA 08"), 0, 50).items.size)
    }

    @Test
    fun `con showScores desactivado el servidor omite las puntuaciones en REST y en eventos`() = runBlocking<Unit> {
        val hidden = venv(settings = { copy(showScores = false) })
        val sub = hidden.app.events.public.subscribe()
        val r = hidden.vote(ip(1), "Tema 01")
        assertNull(r.score); assertNull(r.position)
        assertTrue(hidden.app.queue.state().pending.all { it.score == null })
        assertNull(hidden.app.voting.catalog(ip(1), TrackQuery(), 0, 5).items.first().score)
        val messages = generateSequence { sub.messages.tryReceive().getOrNull() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
        val votes = messages.single { it["type"]!!.jsonPrimitive.content == "votes.updated" }["data"] as JsonObject
        assertEquals("true", votes["hidden"]!!.jsonPrimitive.content)
        assertNull(votes["scores"])

        val shown = venv()
        val sub2 = shown.app.events.public.subscribe()
        val r2 = shown.vote(ip(1), "Tema 01")
        assertEquals(1, r2.score); assertEquals(1, r2.position)
        val data = generateSequence { sub2.messages.tryReceive().getOrNull() }.map { Json.parseToJsonElement(it).jsonObject }
            .single { it["type"]!!.jsonPrimitive.content == "votes.updated" }["data"] as JsonObject
        assertEquals(1, (data["scores"] as JsonObject).size)
    }
}
