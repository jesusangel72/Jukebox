package app.jukebox

import androidx.room.Room
import app.jukebox.errors.ApiError
import app.jukebox.library.BatchTagRequest
import app.jukebox.library.PatchTrack
import app.jukebox.library.TrackQuery
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.configure
import app.jukebox.themes.ActivateRequest
import app.jukebox.themes.RuleDto
import app.jukebox.themes.SessionDto
import app.jukebox.themes.ThemeRequest
import app.jukebox.themes.Transition
import java.nio.file.Files
import kotlin.random.Random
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

/** Servicios de temáticas y sesiones contra SQLite real. Biblioteca: 10 pistas de los 80 (Rock), 10 de los 90 y 10 de los 2000 (Pop). */
class ThemeTest {
    private class Env(val app: Jukebox, val src: FakeLibrarySource)

    private suspend fun env(db: AppDatabase = newDb()): Env {
        val app = newJukebox(db = db).also { it.start() }
        val src = FakeLibrarySource()
        for (i in 1..10) {
            src.add("80/$i.mp3", meta = meta("Ochenta %02d".format(i), "Banda $i", year = 1980 + i % 10, genre = "Rock"))
            src.add("90/$i.mp3", meta = meta("Noventa %02d".format(i), "Dúo $i", year = 1990 + i % 10, genre = "Pop"))
            src.add("00/$i.mp3", meta = meta("Dosmil %02d".format(i), "Solista $i", year = 2000 + i % 10, genre = "Pop"))
        }
        app.scanNow(src)
        return Env(app, src)
    }

    private suspend fun Jukebox.tag(category: String, name: String) = tags.list().first { it.category == category && it.name == name }.id
    private suspend fun Jukebox.track(title: String) = tracks.search(TrackQuery(q = title), 0, 5).items.single().id
    private fun tagRule(id: Long, mode: String = "INCLUDE") = RuleDto(mode, "TAG", id)

    private suspend fun Jukebox.theme(name: String, vararg rules: RuleDto, mode: String = "ANY") =
        themes.create(ThemeRequest(name, rules = rules.toList(), matchMode = mode)).id

    private suspend fun Jukebox.activate(themeId: Long, transition: Transition = Transition()): SessionDto =
        sessions.activate(ActivateRequest(themeId, themes.preview(themeId, "VOTABLE", 0, 1).previewHash, transition))

    private suspend fun Jukebox.votableIds(sessionId: Long): Set<Long> {
        val ids = db.sessions().trackOrigins(sessionId).map { it.trackId }
        return db.tracks().getAll(ids).filter { it.available && !it.blocked }.map { it.id }.toSet()
    }

    // --- caso 1 ---
    @Test
    fun `se puede crear, guardar y volver a activar una tematica`() = runBlocking<Unit> {
        val app = env().app
        val id = app.theme("Fiesta 80", tagRule(app.tag("DECADE", "1980s")))
        val first = app.activate(id)
        assertEquals(10, first.votable)
        assertEquals("ACTIVE", first.status)

        val second = app.activate(id) // volver a activar la misma temática
        assertNotEquals(first.id, second.id)
        assertEquals("ACTIVE", second.status)
        assertEquals(second.id, app.sessions.current()?.id)
        val history = app.sessions.history(0, 10).items
        assertEquals(listOf("ACTIVE", "ENDED"), history.map { it.status })
        assertEquals("REPLACED", history.last().endReason)
        assertEquals(1, history.count { it.status == "ACTIVE" })
    }

    // --- caso 2 ---
    @Test
    fun `los filtros automaticos generan el catalogo esperado`() = runBlocking<Unit> {
        val app = env().app
        val d80 = app.tag("DECADE", "1980s")
        val d90 = app.tag("DECADE", "1990s")
        val rock = app.tag("GENRE", "Rock")
        val pop = app.tag("GENRE", "Pop")

        suspend fun total(name: String, mode: String, vararg rules: RuleDto) =
            app.themes.preview(app.theme(name, *rules, mode = mode), "VOTABLE", 0, 1).total

        assertEquals(10, total("a", "ANY", tagRule(d80)))
        assertEquals(20, total("b", "ANY", tagRule(d80), tagRule(d90)))
        assertEquals(10, total("c", "ALL", tagRule(pop), tagRule(d90)))
        assertEquals(0, total("d", "ALL", tagRule(rock), tagRule(pop)))
        assertEquals(20, total("e", "ANY", tagRule(pop), tagRule(rock), tagRule(d90, "EXCLUDE")), "pop(20)+rock(10) menos 1990s(10)")
        assertEquals(30, total("f", "ANY", RuleDto("INCLUDE", "ALL_LIBRARY")))
        // Rango de años 1985–1994: cinco pistas de los 80 (1985..1989) y cinco de los 90 (1990..1994).
        val range = app.themes.preview(app.theme("g", RuleDto("INCLUDE", "YEAR_RANGE", yearFrom = 1985, yearTo = 1994)), "VOTABLE", 0, 50)
        assertEquals(10, range.total)
        assertEquals(1985..1994, range.items.items.minOf { it.track.year!! }..range.items.items.maxOf { it.track.year!! })
    }

    // --- caso 3 y 4 ---
    @Test
    fun `una inclusion manual anade lo que no cumple los filtros y una exclusion manual prevalece sobre las inclusiones`() = runBlocking<Unit> {
        val app = env().app
        val id = app.theme("Ochentas", tagRule(app.tag("DECADE", "1980s")))
        val noventa = app.track("Noventa 01")
        val ochenta = app.track("Ochenta 01")
        val ochenta2 = app.track("Ochenta 02")

        app.themes.setOverride(id, noventa, "INCLUDE", false)
        app.themes.setOverride(id, ochenta, "EXCLUDE", false)
        val p = app.themes.preview(id, "VOTABLE", 0, 50)
        assertEquals(10, p.total, "10 de los 80 - 1 excluida + 1 de los 90 incluida")
        val ids = p.items.items.associate { it.track.id to it.origin }
        assertEquals("INCLUDE", ids[noventa])
        assertTrue(ochenta !in ids)
        assertEquals(1, app.themes.preview(id, "EXCLUDED_MANUAL", 0, 50).items.total)

        // La exclusión también vence a una regla que la incluiría, y cambiar de acción es un upsert de la misma fila.
        app.themes.setOverride(id, noventa, "EXCLUDE", false)
        assertEquals(9, app.themes.preview(id, "VOTABLE", 0, 1).total)
        assertEquals(2, app.db.themes().overrides(id).size, "una sola fila por pista: no hay contradicciones posibles")

        // Retirar la exclusión devuelve la pista a las reglas.
        app.themes.clearOverride(id, ochenta, false)
        app.themes.clearOverride(id, noventa, false)
        assertEquals(10, app.themes.preview(id, "VOTABLE", 0, 1).total)
        assertEquals(0, app.db.themes().overrides(id).size)
        assertFailsWith<ApiError> { app.themes.clearOverride(id, ochenta2, false) }.also { assertEquals(404, it.status) }

        // No se tocan las etiquetas de la pista por añadirla a una temática.
        app.themes.setOverride(id, noventa, "INCLUDE", false)
        assertEquals(setOf("1990s", "Pop"), app.tracks.get(noventa).tags.map { it.name }.toSet())
    }

    // --- caso 5 ---
    @Test
    fun `una cancion inexistente o no reproducible no aparece como votable`() = runBlocking<Unit> {
        val (app, src) = env().let { it.app to it.src }
        val id = app.theme("Ochentas", tagRule(app.tag("DECADE", "1980s")))
        app.themes.setOverride(id, app.track("Noventa 02"), "INCLUDE", false)

        src.remove("80/1.mp3") // desaparece el archivo
        app.scanNow(src)
        val bloqueada = app.track("Ochenta 02")
        app.tracks.patch(bloqueada, PatchTrack(blocked = true, blockReason = "ruido"))
        src.remove("90/2.mp3") // la incluida a mano también desaparece
        app.scanNow(src)

        val p = app.themes.preview(id, "VOTABLE", 0, 50)
        assertEquals(8, p.total)
        assertEquals(1, p.discarded["BLOCKED"])
        assertEquals(2, p.discarded["UNAVAILABLE"])
        assertTrue(p.warnings.any { it.code == "MANUAL_UNAVAILABLE" })
        assertTrue(p.items.items.none { it.track.id == bloqueada || !it.track.available })

        // Una inexistente no se puede añadir como override.
        assertFailsWith<ApiError> { app.themes.setOverride(id, 99_999, "INCLUDE", false) }.also { assertEquals(404, it.status) }

        // Tras activar, la sesión conserva la selección pero lo votable sigue filtrando por disponibilidad en cada momento.
        val s = app.activate(id)
        assertEquals(8, s.votable)
        assertEquals(11, s.selected, "las 10 de los 80 + la incluida a mano, aunque 3 no sean reproducibles ahora")
    }

    // --- caso 6 ---
    @Test
    fun `la vista previa coincide con el catalogo que se activa - prueba de propiedad con 40 configuraciones aleatorias`() = runBlocking<Unit> {
        val app = env().app
        val rnd = Random(2026)
        val tagIds = listOf(app.tag("DECADE", "1980s"), app.tag("DECADE", "1990s"), app.tag("DECADE", "2000s"), app.tag("GENRE", "Rock"), app.tag("GENRE", "Pop"))
        val all = app.tracks.search(TrackQuery(), 0, 200).items.map { it.id }
        // Algunas pistas no reproducibles de partida.
        all.shuffled(rnd).take(3).forEach { app.tracks.patch(it, PatchTrack(blocked = true)) }

        var activated = 0
        repeat(40) { n ->
            val id = app.theme(
                "prop $n",
                *buildList {
                    repeat(rnd.nextInt(0, 4)) { add(tagRule(tagIds.random(rnd), if (rnd.nextInt(4) == 0) "EXCLUDE" else "INCLUDE")) }
                    if (rnd.nextInt(5) == 0) add(RuleDto("INCLUDE", "YEAR_RANGE", yearFrom = rnd.nextInt(1980, 2000), yearTo = rnd.nextInt(2000, 2010)))
                }.toTypedArray(),
                mode = if (rnd.nextBoolean()) "ALL" else "ANY",
            )
            all.shuffled(rnd).take(rnd.nextInt(0, 6)).forEach { app.themes.setOverride(id, it, if (rnd.nextBoolean()) "INCLUDE" else "EXCLUDE", false) }

            val first = app.themes.preview(id, "VOTABLE", 0, 200)
            val previewIds = first.items.items.map { it.track.id }.toSet()
            assertEquals(first.total, previewIds.size)
            if (first.total == 0) {
                assertFailsWith<ApiError> { app.sessions.activate(ActivateRequest(id, first.previewHash)) }.also { assertEquals("THEME_CATALOG_EMPTY", it.code) }
                assertTrue(first.warnings.any { it.code == "CATALOG_EMPTY" && it.blocking })
            } else {
                val s = app.sessions.activate(ActivateRequest(id, first.previewHash))
                assertEquals(previewIds, app.votableIds(s.id), "configuración $n")
                assertEquals(first.total, s.votable)
                activated++
            }
        }
        assertTrue(activated > 10, "la prueba tiene que activar suficientes configuraciones ($activated)")
    }

    @Test
    fun `la confirmacion falla con PREVIEW_STALE si el resultado cambio desde la vista previa`() = runBlocking<Unit> {
        val (app, src) = env().let { it.app to it.src }
        val id = app.theme("Ochentas", tagRule(app.tag("DECADE", "1980s")))
        val hash = app.themes.preview(id, "VOTABLE", 0, 1).previewHash

        src.remove("80/3.mp3")
        app.scanNow(src) // la biblioteca cambia entre la vista previa y la confirmación
        val e = assertFailsWith<ApiError> { app.sessions.activate(ActivateRequest(id, hash)) }
        assertEquals("PREVIEW_STALE", e.code)
        assertEquals(409, e.status)
        assertNull(app.sessions.current(), "no cambia nada")
        app.sessions.activate(ActivateRequest(id, app.themes.preview(id, "VOTABLE", 0, 1).previewHash))
    }

    // --- caso 7 ---
    @Test
    fun `el cambio de tematica cierra la sesion anterior, congela la configuracion y valida la politica de transicion`() = runBlocking<Unit> {
        val app = env().app
        val a = app.theme("Ochentas", tagRule(app.tag("DECADE", "1980s")))
        val b = app.theme("Pop", tagRule(app.tag("GENRE", "Pop")))
        val s1 = app.activate(a)
        val events = app.events.public.subscribe()
        val s2 = app.activate(b, Transition(current = "SKIP_NOW", adminEntries = "KEEP"))

        val old = app.db.sessions().get(s1.id)!!
        assertEquals("ENDED", old.status)
        assertEquals("REPLACED", old.endReason)
        assertTrue(old.endedAt != null)
        assertEquals(s2.id, app.db.appState().get()!!.activeMusicSessionId)
        assertEquals(1, app.sessions.history(0, 10).items.count { it.status == "ACTIVE" })
        // El historial conserva lo que se vio en la sesión anterior, aunque la temática cambie después.
        app.themes.setRules(a, emptyList())
        assertEquals(10, app.db.sessions().selectedCount(s1.id))
        assertEquals("Ochentas", app.db.sessions().get(s1.id)!!.themeNameSnapshot)
        assertTrue(app.db.sessions().get(s2.id)!!.configSnapshot.contains("SKIP_NOW"), "la política elegida queda en el snapshot")

        // Los clientes reciben el cambio; las reglas internas nunca salen por el canal público.
        val types = generateSequence { events.messages.tryReceive().getOrNull() }.map { Regex("\"type\":\"([^\"]+)\"").find(it)!!.groupValues[1] }.toList()
        assertEquals(setOf("theme.updated", "session.updated", "catalog.updated", "queue.updated", "votes.updated"), types.toSet())
        assertTrue("themes.updated" !in types, "los eventos de administración no salen por el canal público")

        assertFailsWith<ApiError> { app.activate(b, Transition(current = "OTRA")) }.also { assertEquals("VALIDATION_ERROR", it.code) }
        assertFailsWith<ApiError> { app.activate(b, Transition(adminEntries = "NADA")) }.also { assertEquals("VALIDATION_ERROR", it.code) }
        assertEquals(s2.id, app.sessions.current()?.id, "una activación rechazada no cambia nada")

        app.themes.setArchived(a, true)
        assertFailsWith<ApiError> { app.sessions.activate(ActivateRequest(a, "x")) }.also { assertEquals("THEME_ARCHIVED", it.code) }

        app.sessions.end(Transition())
        assertNull(app.sessions.current())
        assertNull(app.db.appState().get()!!.activeMusicSessionId)
        assertFailsWith<ApiError> { app.sessions.end(Transition()) }.also { assertEquals("SESSION_INACTIVE", it.code) }
    }

    @Test
    fun `editar una tematica no altera la sesion en marcha hasta aplicar los cambios`() = runBlocking<Unit> {
        val app = env().app
        val id = app.theme("Ochentas", tagRule(app.tag("DECADE", "1980s")))
        val s = app.activate(id)
        assertEquals(10, s.votable)
        assertEquals(1, s.catalogVersion)

        app.themes.setRules(id, listOf(tagRule(app.tag("DECADE", "1980s")), tagRule(app.tag("DECADE", "1990s"))))
        app.themes.setOverride(id, app.track("Ochenta 01"), "EXCLUDE", false)
        assertEquals(10, app.sessions.current()!!.votable, "la sesión sigue igual")

        val pending = app.sessions.currentWithPending().pending!!
        assertEquals(10, pending.added)
        assertEquals(1, pending.removed)
        assertEquals("Ochenta 01", pending.removedTracks.single().title)

        val stale = assertFailsWith<ApiError> { app.sessions.apply("hash-viejo") }
        assertEquals("PREVIEW_STALE", stale.code)
        val applied = app.sessions.apply(pending.previewHash)
        assertEquals(2, applied.catalogVersion)
        assertEquals(19, applied.votable)
        assertNull(app.sessions.currentWithPending().pending?.takeIf { it.added + it.removed > 0 })
        assertEquals(applied.votable, app.themes.preview(id, "VOTABLE", 0, 1).total, "tras aplicar, sesión ≡ vista previa")

        // Aplicar sin cambios no sube la versión.
        assertEquals(2, app.sessions.apply(null).catalogVersion)
        // Acción rápida durante la sesión: override + recálculo en la misma transacción.
        app.themes.setOverride(id, app.track("Noventa 01"), "EXCLUDE", true)
        assertEquals(3, app.sessions.current()!!.catalogVersion)
        assertEquals(18, app.sessions.current()!!.votable)
        // Con una temática que no es la de la sesión, la acción rápida se rechaza.
        val other = app.theme("Otra", tagRule(app.tag("GENRE", "Rock")))
        assertFailsWith<ApiError> { app.themes.setOverride(other, app.track("Ochenta 02"), "EXCLUDE", true) }.also { assertEquals("THEME_NOT_ACTIVE", it.code) }
        assertEquals(0, app.db.themes().overrides(other).size, "la transacción entera se deshace")
        // Un cambio que vaciaría el catálogo no se aplica.
        app.themes.setRules(id, emptyList())
        app.db.themes().overrides(id).forEach { app.themes.clearOverride(id, it.trackId, false) }
        assertFailsWith<ApiError> { app.sessions.apply(null) }.also { assertEquals("THEME_CATALOG_EMPTY", it.code) }
        assertEquals(18, app.sessions.current()!!.votable)
    }

    @Test
    fun `advertencias - catalogo vacio bloquea, pocas canciones avisa y una etiqueta desactivada deja la regla invalida`() = runBlocking<Unit> {
        val app = env().app
        val vacia = app.theme("Vacía")
        assertTrue(app.themes.preview(vacia, "VOTABLE", 0, 10).warnings.single { it.code == "CATALOG_EMPTY" }.blocking)
        assertFailsWith<ApiError> { app.activate(vacia) }.also { assertEquals("THEME_CATALOG_EMPTY", it.code) }

        val rock = app.tag("GENRE", "Rock")
        val id = app.theme("Rock", tagRule(rock))
        val small = app.themes.preview(id, "VOTABLE", 0, 10)
        assertEquals(listOf("CATALOG_SMALL"), small.warnings.map { it.code }, "10 < 20 canciones: avisa pero no bloquea")
        assertTrue(small.warnings.none { it.blocking })

        app.tags.setActive(rock, false)
        val p = app.themes.preview(id, "VOTABLE", 0, 10)
        assertEquals(0, p.total)
        assertTrue(p.warnings.any { it.code == "INVALID_RULE" })
        assertTrue(app.themes.get(id).rules.single().invalid)
        // Las reglas no se pueden guardar con datos incoherentes.
        assertFailsWith<ApiError> { app.themes.setRules(id, listOf(RuleDto("INCLUDE", "YEAR_RANGE", yearFrom = 1990, yearTo = 1980))) }
        assertFailsWith<ApiError> { app.themes.setRules(id, listOf(RuleDto("INCLUDE", "TAG", tagId = 99_999))) }
        assertFailsWith<ApiError> { app.themes.setRules(id, listOf(RuleDto("EXCLUDE", "ALL_LIBRARY"))) }
        assertFailsWith<ApiError> { app.themes.setRules(id, listOf(RuleDto("INCLUDE", "YEAR_RANGE"))) }
        assertEquals(1, app.themes.get(id).rules.size, "las reglas rechazadas no cambian nada")
    }

    @Test
    fun `fusionar etiquetas reescribe las reglas de las tematicas y los nombres de tematica no se repiten`() = runBlocking<Unit> {
        val app = env().app
        val a = app.tags.create("Alegre", "MOOD", null, null, null).id
        val b = app.tags.create("Fiestera", "MOOD", null, null, null).id
        val ochenta = app.tracks.search(TrackQuery(q = "Ochenta"), 0, 50).items.map { it.id }
        app.tracks.batchTags(BatchTagRequest(trackIds = ochenta, add = listOf(a)))
        val id = app.theme("Alegres", tagRule(a))
        assertEquals(10, app.themes.preview(id, "VOTABLE", 0, 1).total)

        app.tags.merge(a, b)
        assertEquals(b, app.themes.get(id).rules.single().tagId)
        assertEquals(10, app.themes.preview(id, "VOTABLE", 0, 1).total, "la temática sigue funcionando tras la fusión")
        assertFailsWith<ApiError> { app.themes.setRules(id, listOf(tagRule(a))) }.also { assertEquals("TAG_MERGED", it.code) }

        assertFailsWith<ApiError> { app.themes.create(ThemeRequest("  alegres ")) }.also { assertEquals("THEME_DUPLICATE", it.code) }
        val copy = app.themes.duplicate(id, null)
        assertEquals("Alegres (copia)", copy.name)
        assertEquals(b, copy.rules.single().tagId)
        assertEquals("Alegres (copia) 2", app.themes.duplicate(id, null).name)
    }

    @Test
    fun `las plantillas de la primera ejecucion existen y no se vuelven a crear`() = runBlocking<Unit> {
        val app = env().app
        val names = app.themes.list().map { it.name }
        assertTrue(names.containsAll(listOf("Años 80", "Pop de los 90", "Rock clásico", "Música española", "Fiesta latina", "Indie y alternativa", "Para bailar", "Baladas", "Fiesta de verano", "Selección personalizada")))
        assertEquals(10, names.size)
        app.themes.seedDefaults()
        assertEquals(10, app.themes.list().size)
        val rock = app.themes.list().first { it.name == "Rock clásico" }
        assertEquals(10, app.themes.preview(rock.id, "VOTABLE", 0, 1).total, "Rock ∧ 1955–1989")
        // La plantilla no es obligatoria: se puede editar y archivar.
        app.themes.update(rock.id, ThemeRequest("Rock de siempre", "x", "ALL"))
        assertTrue(app.themes.setArchived(rock.id, true).archived)
    }

    // --- caso 8 ---
    @Test
    fun `las tematicas y la sesion activa se conservan despues de reiniciar la aplicacion`() = runBlocking<Unit> {
        val file = Files.createTempFile("jukebox-restart", ".db").toFile().apply { deleteOnExit() }
        fun open() = Room.databaseBuilder<AppDatabase>(file.absolutePath).configure()

        val db1 = open()
        val e1 = env(db1)
        val id = e1.app.theme("Ochentas", tagRule(e1.app.tag("DECADE", "1980s")))
        e1.app.themes.setOverride(id, e1.app.track("Noventa 03"), "INCLUDE", false)
        val session = e1.app.activate(id)
        db1.close()

        val db2 = open()
        val app = newJukebox(db = db2).also { it.start() }
        assertEquals(1, app.themes.list().count { it.name == "Ochentas" }, "no se duplican las plantillas ni la temática")
        assertEquals(11, app.themes.list().size, "10 plantillas + la creada")
        val detail = app.themes.get(id)
        assertEquals(1, detail.rules.size)
        assertEquals("Noventa 03", detail.overrides.single().track.title)
        val current = app.sessions.current()!!
        assertEquals(session.id, current.id)
        assertEquals(11, current.votable)
        assertEquals(session.id, app.db.appState().get()!!.activeMusicSessionId)
        assertEquals(11, app.themes.preview(id, "VOTABLE", 0, 1).total)
        db2.close()
    }

    @Test
    fun `activaciones concurrentes dejan exactamente una sesion activa`() = runBlocking<Unit> {
        val app = env().app
        val ids = listOf("Rock", "Pop").map { g -> app.theme("T $g", tagRule(app.tag("GENRE", g))) } + app.theme("T 80", tagRule(app.tag("DECADE", "1980s")))
        val hashes = ids.associateWith { app.themes.preview(it, "VOTABLE", 0, 1).previewHash }
        (1..12).map { n ->
            async(Dispatchers.Default) { runCatching { app.sessions.activate(ActivateRequest(ids[n % 3], hashes.getValue(ids[n % 3]))) } }
        }.awaitAll().also { r -> assertTrue(r.all { it.isSuccess }, r.mapNotNull { it.exceptionOrNull() }.toString()) }

        val all = app.sessions.history(0, 50).items
        assertEquals(12, all.size)
        assertEquals(1, all.count { it.status == "ACTIVE" })
        assertEquals(11, all.count { it.endReason == "REPLACED" })
        assertEquals(all.single { it.status == "ACTIVE" }.id, app.db.appState().get()!!.activeMusicSessionId)
    }
}
