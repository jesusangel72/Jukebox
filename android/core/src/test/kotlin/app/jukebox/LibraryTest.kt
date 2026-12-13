package app.jukebox

import app.jukebox.errors.ApiError
import app.jukebox.library.AudioMetadata
import app.jukebox.library.BatchTagRequest
import app.jukebox.library.DeleteFilesRequest
import app.jukebox.library.DirectoryLibrarySource
import app.jukebox.library.PatchTrack
import app.jukebox.library.TrackQuery
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryTest {
    private suspend fun env(): Pair<Jukebox, FakeLibrarySource> = newJukebox().also { it.start() } to FakeLibrarySource()

    private suspend fun Jukebox.all() = tracks.search(TrackQuery(), 0, 200).items
    private suspend fun Jukebox.tagId(category: String, name: String) =
        tags.list().first { it.category == category && it.name == name }.id

    @Test
    fun `el primer escaneo crea pistas con metadatos y etiquetas inferidas`() = runBlocking {
        val (app, src) = env()
        src.add("a/queen.mp3", meta = meta("Bohemian Rhapsody", "Queen", "A Night at the Opera", 1975, "Rock; Glam"))
        src.add("b/sin_tags.mp3", meta = AudioMetadata())

        val r = app.scanNow(src)
        assertEquals("DONE", r.state)
        assertEquals(2, r.added)

        val q = app.all().first { it.title == "Bohemian Rhapsody" }
        assertEquals(1975, q.year)
        assertEquals(setOf("1970s", "Rock", "Glam"), q.tags.map { it.name }.toSet())
        assertTrue(q.tags.all { it.source == "IMPORT" }, "lo que viene del archivo no lo sustituye una búsqueda de metadatos")
        assertEquals("sin_tags", app.all().first { it.artist == "" }.title, "sin etiquetas usa el nombre del archivo")
    }

    @Test
    fun `reescanear sin cambios no lee archivos ni modifica nada`() = runBlocking {
        val (app, src) = env()
        repeat(5) { src.add("p$it.mp3", meta = meta("T$it")) }
        app.scanNow(src)
        val readsAfterFirst = src.reads
        val r = app.scanNow(src)
        assertEquals(0, r.added + r.updated + r.moved + r.missing)
        assertEquals(readsAfterFirst, src.reads, "ruta rápida: misma uri, tamaño y fecha")
        assertEquals(5, app.all().size)
    }

    @Test
    fun `la reindexacion conserva etiquetas manuales, ano manual y bloqueo`() = runBlocking {
        val (app, src) = env()
        src.add("x.mp3", meta = meta("Vieja", year = 1985))
        app.scanNow(src)
        val id = app.all().single().id
        val fiesta = app.tags.create("Fiesta", "OCCASION", null, "#ff0000", "🎉").id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(id), add = listOf(fiesta)))
        app.tracks.patch(id, PatchTrack(releaseYearManual = 1984, blocked = true, blockReason = "ruido"))

        // El archivo cambia (nueva fecha y título corregido en los metadatos).
        src.files["x.mp3"]!!.mtime = 9_999
        src.files["x.mp3"]!!.meta = meta("Nueva", year = 1990)
        val r = app.scanNow(src)
        assertEquals(1, r.updated)

        val t = app.tracks.get(id)
        assertEquals("Nueva", t.title)
        assertEquals(1984, t.year, "el año manual gana sobre el del archivo")
        assertTrue(t.blocked)
        assertTrue("Fiesta" in t.tags.map { it.name })
        assertEquals("MANUAL", t.tags.first { it.name == "Fiesta" }.source)
    }

    @Test
    fun `una etiqueta inferida que el admin quita no vuelve tras reindexar`() = runBlocking {
        val (app, src) = env()
        src.add("x.mp3", meta = meta("Uno", genre = "Pop"))
        app.scanNow(src)
        val id = app.all().single().id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(id), remove = listOf(app.tagId("GENRE", "Pop"))))
        src.files["x.mp3"]!!.mtime = 5
        app.scanNow(src)
        assertFalse("Pop" in app.tracks.get(id).tags.map { it.name })
    }

    @Test
    fun `un archivo movido o renombrado es la misma pista`() = runBlocking {
        val (app, src) = env()
        src.add("viejo/a.mp3", meta = meta("A"))
        app.scanNow(src)
        val before = app.all().single()
        app.tracks.patch(before.id, PatchTrack(blocked = true))

        src.move("viejo/a.mp3", "nuevo/renombrada.mp3")
        val r = app.scanNow(src)
        assertEquals(1, r.moved)
        assertEquals(0, r.added)
        assertEquals(0, r.missing)
        val after = app.all().single()
        assertEquals(before.id, after.id)
        assertTrue(after.available && after.blocked)
        assertEquals(before.tags, after.tags)
    }

    @Test
    fun `una copia identica se ignora como duplicado`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", seed = "misma", meta = meta("A"))
        src.add("copia.mp3", seed = "misma", meta = meta("A"))
        val r = app.scanNow(src)
        assertEquals(1, r.added)
        assertEquals(1, r.duplicates)
        assertEquals(1, app.all().size)
        // Si desaparece el original, la copia pasa a ser el archivo de la pista.
        src.remove("a.mp3")
        val r2 = app.scanNow(src)
        assertEquals(1, r2.moved)
        assertTrue(app.all().single().available)
    }

    @Test
    fun `un archivo desaparecido se marca pero conserva etiquetas y datos, y se recupera si vuelve`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        val a = app.all().first { it.title == "A" }
        val fiesta = app.tags.create("Fiesta", "OCCASION", null, null, null).id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(a.id), add = listOf(fiesta)))

        val saved = src.files["a.mp3"]!!
        src.remove("a.mp3")
        val r = app.scanNow(src)
        assertEquals(1, r.missing)
        val gone = app.tracks.get(a.id)
        assertFalse(gone.available)
        assertEquals("FILE_MISSING", gone.unavailableReason)
        assertNotNull(gone.missingSince)
        assertTrue("Fiesta" in gone.tags.map { it.name })

        src.files["a.mp3"] = saved
        app.scanNow(src)
        assertTrue(app.tracks.get(a.id).available)
        assertNull(app.tracks.get(a.id).unavailableReason)
    }

    @Test
    fun `un escaneo incompleto no marca nada como desaparecido`() = runBlocking {
        val (app, src) = env()
        repeat(3) { src.add("p$it.mp3", meta = meta("T$it")) }
        app.scanNow(src)

        src.unavailable = true // tarjeta SD retirada: la raíz lanza
        val aborted = app.scanNow(src)
        assertEquals("ABORTED", aborted.state)
        assertTrue(aborted.message!!.startsWith("SOURCE_UNAVAILABLE"))
        assertEquals(3, app.all().count { it.available })

        src.unavailable = false
        val saved = src.files.toMap()
        src.files.clear() // la fuente “funciona” pero devuelve 0 archivos
        val empty = app.scanNow(src)
        assertEquals("ABORTED", empty.state)
        assertTrue(empty.message!!.startsWith("EMPTY_SCAN"))
        assertEquals(3, app.all().count { it.available })

        val forced = app.scanNow(src, allowEmpty = true)
        assertEquals(3, forced.missing)
        src.files.putAll(saved)
    }

    @Test
    fun `un archivo ilegible no hace desaparecer su pista ni aborta el escaneo`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        src.files["a.mp3"]!!.mtime = 77
        src.unreadable = setOf("fake:///a.mp3")
        val r = app.scanNow(src)
        assertEquals("DONE", r.state)
        assertEquals(1, r.errors)
        assertEquals(0, r.missing)
        assertEquals(2, app.all().count { it.available })
    }

    @Test
    fun `un archivo reescrito en la misma ruta con los mismos datos conserva la pista`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", seed = "v1", meta = meta("A", "X", "Y"))
        app.scanNow(src)
        val id = app.all().single().id
        src.files["a.mp3"]!!.content = src.content("v2", 4_100) // p. ej. se reescribieron las etiquetas ID3
        src.files["a.mp3"]!!.mtime = 5
        val r = app.scanNow(src)
        assertEquals(1, r.updated)
        assertEquals(0, r.added)
        assertEquals(listOf(id), app.all().map { it.id })
    }

    @Test
    fun `reparar referencia - candidato por identidad logica conserva id y etiquetas`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", seed = "orig", meta = meta("Canción", "Ana", "Disco"))
        app.scanNow(src)
        val old = app.all().single()
        val fiesta = app.tags.create("Fiesta", "OCCASION", null, null, null).id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(old.id), add = listOf(fiesta)))

        // El archivo se vuelve a codificar y se guarda en otra carpeta: otro contenido, mismos datos.
        src.remove("a.mp3")
        src.add("reencodificada/a.mp3", seed = "otro", meta = meta("Canción", "Ana", "Disco"), size = 5_000)
        app.scanNow(src)
        assertEquals(2, app.tracks.search(TrackQuery(), 0, 10).total, "se ve como pista nueva + desaparecida")

        val cands = app.tracks.missingWithCandidates().single()
        assertEquals(old.id, cands.track.id)
        val newId = cands.candidates.single().id
        app.tracks.relink(old.id, newId)

        val all = app.all()
        assertEquals(listOf(old.id), all.map { it.id })
        assertTrue(all.single().available)
        assertTrue("Fiesta" in all.single().tags.map { it.name })
        assertEquals(0, app.tracks.missingWithCandidates().size)
        assertFailsWith<ApiError> { app.tracks.relink(old.id, newId) }
        Unit
    }

    @Test
    fun `las etiquetas no se duplican por mayusculas, acentos ni espacios y se pueden editar y desactivar`() = runBlocking {
        val (app, _) = env()
        val t = app.tags.create("Romántica", "MOOD", null, "#ff00aa", null)
        for (dup in listOf("romantica", "  ROMÁNTICA ", "Romantica  ")) {
            val e = assertFailsWith<ApiError> { app.tags.create(dup, "MOOD", null, null, null) }
            assertEquals("TAG_DUPLICATE", e.code)
        }
        app.tags.create("Romántica", "CUSTOM", null, null, null) // otra categoría: permitido
        assertFailsWith<ApiError> { app.tags.create("x", "NO_EXISTE", null, null, null) }
        assertFailsWith<ApiError> { app.tags.create("x", "MOOD", null, "rojo", null) }

        val renamed = app.tags.update(t.id, "Muy romántica", "para cenas", "#112233", "💕")
        assertEquals("muy romantica", renamed.normalizedName)
        app.tags.create("Alegre", "MOOD", null, null, null)
        assertFailsWith<ApiError> { app.tags.update(t.id, "alegre", null, null, null) }

        app.tags.setActive(t.id, false)
        assertFalse(app.tags.list().first { it.id == t.id }.active)
    }

    @Test
    fun `no se pueden asignar etiquetas desactivadas pero las asignaciones previas se conservan`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", meta = meta("A"))
        app.scanNow(src)
        val id = app.all().single().id
        val mood = app.tags.create("Triste", "MOOD", null, null, null).id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(id), add = listOf(mood)))
        app.tags.setActive(mood, false)
        assertEquals(1, app.tags.list().first { it.id == mood }.trackCount)
        assertFailsWith<ApiError> { app.tracks.batchTags(BatchTagRequest(trackIds = listOf(id), add = listOf(mood))) }
        assertTrue("Triste" in app.tracks.get(id).tags.map { it.name })
    }

    @Test
    fun `fusionar etiquetas mueve las asignaciones y MANUAL prevalece`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", meta = meta("A", genre = "Rock"))
        src.add("b.mp3", meta = meta("B", genre = "Rock and roll"))
        app.scanNow(src)
        val rock = app.tagId("GENRE", "Rock")
        val rnr = app.tagId("GENRE", "Rock and roll")
        val a = app.all().first { it.title == "A" }
        val b = app.all().first { it.title == "B" }
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(a.id), add = listOf(rnr))) // A: Rock (inferida) + R&R (manual)

        assertFailsWith<ApiError> { app.tags.merge(rnr, app.tagId("DECADE", "1980s")) } // distinta categoría
        assertEquals(2, app.tags.merge(rnr, rock))

        assertNull(app.tags.list().firstOrNull { it.id == rnr }, "la fusionada deja de listarse")
        val ta = app.tracks.get(a.id).tags.filter { it.id == rock }.single()
        assertEquals("MANUAL", ta.source, "la asignación manual prevalece sobre la inferida")
        assertTrue(app.tracks.get(b.id).tags.any { it.id == rock })
    }

    @Test
    fun `asignacion en lote por ids y por filtro, y retirada`() = runBlocking {
        val (app, src) = env()
        repeat(6) { src.add("p$it.mp3", meta = meta("Tema $it", if (it < 4) "Ana" else "Beto", year = if (it < 4) 1985 else 1995)) }
        app.scanNow(src)
        val baile = app.tags.create("Brindis", "OCCASION", null, null, null).id
        val cena = app.tags.create("Postre", "OCCASION", null, null, null).id

        val ids = app.all().take(2).map { it.id }
        assertEquals(2, app.tracks.batchTags(BatchTagRequest(trackIds = ids, add = listOf(baile))))
        assertEquals(4, app.tracks.batchTags(BatchTagRequest(filter = TrackQuery(q = "ana"), add = listOf(cena))))
        assertEquals(2, app.tracks.search(TrackQuery(tagIds = listOf(baile)), 0, 10).total)
        assertEquals(4, app.tracks.search(TrackQuery(tagIds = listOf(cena)), 0, 10).total)

        app.tracks.batchTags(BatchTagRequest(filter = TrackQuery(), remove = listOf(baile)))
        assertEquals(0, app.tags.list().first { it.id == baile }.trackCount)
        assertFailsWith<ApiError> { app.tracks.batchTags(BatchTagRequest(add = listOf(baile))) }
        assertFailsWith<ApiError> { app.tracks.batchTags(BatchTagRequest(trackIds = listOf(999_999), add = listOf(baile))) }
        assertEquals(4, app.tags.list().first { it.id == cena }.trackCount, "una operación fallida no deja cambios a medias")
    }

    @Test
    fun `busqueda por titulo, artista y album sin acentos ni comodines, con filtros de etiquetas`() = runBlocking {
        val (app, src) = env()
        src.add("1.mp3", meta = meta("Canción del mariachi", "Los Lobos", "La Bamba", 1987, "Rock"))
        src.add("2.mp3", meta = meta("100% Pop_Hit", "Diva", "Éxitos", 1999, "Pop"))
        src.add("3.mp3", meta = meta("Otra", "Diva", "Baladas", 1987, "Pop"))
        src.add("4.mp3", meta = meta("Hips Don't Lie", "Shakira", "Oral Fixation", 2006, null))
        app.scanNow(src)
        suspend fun titles(q: TrackQuery) = app.tracks.search(q, 0, 50).items.map { it.title }.sorted()

        for (q in listOf("hips dont lie", "don't", "dont", "DON’T lie")) assertEquals(listOf("Hips Don't Lie"), titles(TrackQuery(q = q)), "apóstrofo opcional: $q")
        assertEquals(listOf("Canción del mariachi"), titles(TrackQuery(q = "CANCION")))
        assertEquals(listOf("Canción del mariachi"), titles(TrackQuery(q = "mariachi lobos bamba")))
        assertEquals(listOf("100% Pop_Hit", "Otra"), titles(TrackQuery(q = "diva")))
        assertEquals(listOf("100% Pop_Hit"), titles(TrackQuery(q = "100%")))
        assertEquals(listOf("100% Pop_Hit"), titles(TrackQuery(q = "pop_hit")))
        assertEquals(listOf("100% Pop_Hit"), titles(TrackQuery(q = "_")), "_ es literal, no comodín")
        assertEquals(emptyList(), titles(TrackQuery(q = "%%%x")))

        val pop = app.tagId("GENRE", "Pop"); val rock = app.tagId("GENRE", "Rock"); val d80 = app.tagId("DECADE", "1980s")
        assertEquals(listOf("100% Pop_Hit", "Canción del mariachi", "Otra"), titles(TrackQuery(tagIds = listOf(pop, rock))), "misma categoría: OR")
        assertEquals(listOf("Canción del mariachi", "Otra"), titles(TrackQuery(tagIds = listOf(pop, rock, d80))), "categorías distintas: AND")
        assertEquals(listOf("Otra"), titles(TrackQuery(q = "diva", tagIds = listOf(d80))))

        val page = app.tracks.search(TrackQuery(), 1, 2)
        assertEquals(4, page.total)
        assertEquals(2, page.items.size)
    }

    @Test
    fun `el año manual y el bloqueo se validan y quedan auditados`() = runBlocking {
        val (app, src) = env()
        src.add("a.mp3", meta = meta("A"))
        app.scanNow(src)
        val id = app.all().single().id
        assertFailsWith<ApiError> { app.tracks.patch(id, PatchTrack(releaseYearManual = 1500)) }
        assertEquals(2001, app.tracks.patch(id, PatchTrack(releaseYearManual = 2001)).year)
        assertEquals(1985, app.tracks.patch(id, PatchTrack(clearReleaseYear = true)).year)
        val blocked = app.tracks.patch(id, PatchTrack(blocked = true, blockReason = "mala calidad"))
        assertEquals("mala calidad", blocked.blockReason)
        assertNull(app.tracks.patch(id, PatchTrack(blocked = false)).blockReason)
        assertTrue(app.db.audit().page(50, 0).count { it.action == "TRACK_UPDATED" } >= 4)
    }

    @Test
    fun `solo un escaneo a la vez`() = runBlocking {
        val (app, _) = env()
        assertTrue(app.indexer.tryAcquire())
        assertEquals("RUNNING", app.indexer.progress.value.state, "el estado es visible al instante")
        assertFalse(app.indexer.tryAcquire())
        assertFailsWith<ApiError> { app.tracks.relink(1, 2) } // reparar durante un escaneo está prohibido
        Unit
    }

    @Test
    fun `editar el título cambia la base de datos y, si se pide, también el archivo`() = runBlocking {
        val (app, src) = env()
        app.librarySource = src // necesaria para renombrar el archivo
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        val a = app.all().first { it.title == "A" }

        // Sin renombrar: solo la base de datos; el archivo se queda donde está.
        assertEquals("A2", app.tracks.patch(a.id, PatchTrack(title = " A2 ")).title, "se recorta el espacio sobrante")
        assertEquals(listOf("A2"), app.tracks.search(TrackQuery(q = "A2"), 0, 10).items.map { it.title }, "la búsqueda usa el texto nuevo")
        assertNotNull(src.files["a.mp3"])

        // Con renombrado: el archivo pasa a llamarse como el título; como la uri también se actualiza,
        // el reescaneo lo ve sin cambios y el título manual se conserva.
        assertEquals("A3", app.tracks.patch(a.id, PatchTrack(title = "A3", renameFile = true)).title)
        assertNull(src.files["a.mp3"])
        assertNotNull(src.files["A3.mp3"])
        val rescan = app.scanNow(src)
        assertEquals(0, rescan.added + rescan.moved + rescan.missing, "sin duplicados ni desaparecidas")
        assertEquals("A3", app.tracks.get(a.id).title)
        assertEquals(2, app.all().size)
    }

    @Test
    fun `renombrar a un nombre ya ocupado falla sin tocar nada`() = runBlocking {
        val (app, src) = env()
        app.librarySource = src
        src.add("a.mp3", meta = meta("A"))
        src.add("Ocupado.mp3", meta = meta("Ocupado"))
        app.scanNow(src)
        val a = app.all().first { it.title == "A" }
        assertFailsWith<ApiError> { app.tracks.patch(a.id, PatchTrack(title = "Ocupado", renameFile = true)) }
        assertNotNull(src.files["a.mp3"], "el archivo original sigue en su sitio")
        assertEquals("A", app.tracks.get(a.id).title, "la base de datos no cambia si el renombrado falla")
    }

    @Test
    fun `renombrar conserva el resto del nombre del archivo`() = runBlocking {
        val dir = Files.createTempDirectory("renombrar").toFile().apply { deleteOnExit() }
        File(dir, "01 - Queen - Bohemian.mp3").writeBytes(ByteArray(3_000) { it.toByte() })
        val app = newJukebox().also { it.start() }
        app.librarySource = DirectoryLibrarySource(dir)
        app.scanNow(app.librarySource!!)
        val t = app.all().single()
        assertEquals("Bohemian", t.title, "sin etiquetas el título viene deducido del nombre")

        app.tracks.patch(t.id, PatchTrack(title = "Bohemian Rhapsody", renameFile = true))
        assertEquals(listOf("01 - Queen - Bohemian Rhapsody.mp3"), dir.listFiles()!!.map { it.name }, "cambia solo el título dentro del nombre")
        assertEquals("Bohemian Rhapsody", app.tracks.get(t.id).title)
    }

    @Test
    fun `borrar archivos deja las pistas desaparecidas pero en la base de datos`() = runBlocking {
        val (app, src) = env()
        app.librarySource = src // necesaria para borrar archivos
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        val ids = app.all().map { it.id }

        val r = app.tracks.deleteFiles(DeleteFilesRequest(trackIds = ids))
        assertEquals(2, r.deleted)
        assertEquals(0, src.files.size)
        assertEquals(2, app.all().size, "las pistas siguen en el catálogo")
        assertTrue(app.all().none { it.available })
    }

    @Test
    fun `borrar también de la base de datos elimina pistas, etiquetas asignadas e historial`() = runBlocking {
        val (app, src) = env()
        app.librarySource = src // necesaria para borrar archivos
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        val a = app.all().first { it.title == "A" }
        val fiesta = app.tags.create("Fiesta", "OCCASION", null, null, null).id
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(a.id), add = listOf(fiesta)))
        val ids = app.all().map { it.id }

        val r = app.tracks.deleteFiles(DeleteFilesRequest(trackIds = ids, alsoDeleteFromDatabase = true))
        assertEquals(2, r.deleted)
        assertEquals(2, r.dbDeleted)
        assertEquals(0, r.playing)
        assertEquals(0, src.files.size)
        assertEquals(0, app.db.tracks().count(), "las pistas ya no existen en la base de datos")
        assertTrue("Fiesta" in app.tags.list().map { it.name }, "la etiqueta sigue existiendo, ya sin pistas")
        assertTrue(app.db.audit().page(50, 0).any { it.action == "TRACKS_DELETED" })
    }

    @Test
    fun `las desaparecidas se pueden borrar de la base de datos sin carpeta configurada`() = runBlocking {
        val (app, src) = env() // librarySource nula: el borrado en base de datos no la necesita
        src.add("a.mp3", meta = meta("A"))
        src.add("b.mp3", meta = meta("B"))
        app.scanNow(src)
        val a = app.all().first { it.title == "A" }
        src.remove("a.mp3")
        app.scanNow(src)
        assertFalse(app.tracks.get(a.id).available)

        // Las disponibles se rechazan: mientras el archivo siga en la carpeta, el escaneo volvería a crear la pista.
        val b = app.all().first { it.title == "B" }
        assertFailsWith<ApiError> { app.tracks.deleteFromDatabase(DeleteFilesRequest(trackIds = listOf(b.id))) }
        assertFailsWith<ApiError> { app.tracks.deleteFromDatabase(DeleteFilesRequest(trackIds = listOf(a.id, b.id))) }

        assertEquals(1, app.tracks.deleteFromDatabase(DeleteFilesRequest(trackIds = listOf(a.id))).deleted)
        assertEquals(listOf("B"), app.all().map { it.title })
        assertTrue(app.db.audit().page(50, 0).any { it.action == "TRACKS_DELETED" })
    }
}
