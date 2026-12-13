package app.jukebox

import app.jukebox.covers.CoverFinder
import app.jukebox.covers.CoverService
import app.jukebox.covers.ImageSniffer
import app.jukebox.covers.ItunesCoverFinder
import app.jukebox.errors.ApiError
import app.jukebox.library.TrackQuery
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun jpeg(seed: Int = 1) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), seed.toByte(), 1, 2, 3)
private fun png() = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)

/** Buscador falso: contesta lo que se le diga por título de canción y cuenta las llamadas. */
private class FakeFinder(val answers: MutableMap<String, ByteArray?> = HashMap()) : CoverFinder {
    val calls = ArrayList<String>()
    var offline = false
    override suspend fun find(artist: String, title: String): ByteArray? {
        calls += title
        if (offline) throw IOException("sin red")
        return answers[title]
    }
}

class CoverTest {
    private class Env(val finder: FakeFinder?, val clock: FakeClock = FakeClock()) {
        val app = newJukebox(clock)
        val src = FakeLibrarySource()
        val covers = CoverService(app.db, app.writer, app.audit, clock, app.settings, { src }, finder, throttleMs = 0)
        suspend fun scan() = app.scanNow(src)
        suspend fun id(title: String) = app.tracks.search(TrackQuery(q = title), 0, 1).items.single().id
    }

    @Test
    fun `la incrustada gana y solo se busca en Internet lo que falta`() = runBlocking<Unit> {
        val e = Env(FakeFinder(mutableMapOf("Dos" to jpeg(2), "Cuatro" to jpeg(3)))) // contesta por título de canción
        e.src.add("a.mp3", meta = meta("Uno", album = "A")).also { e.src.files["a.mp3"]!!.cover = jpeg(1) }
        e.src.add("b.mp3", meta = meta("Dos", album = "B"))
        e.src.add("c.mp3", meta = meta("Tres", album = "")) // no hay resultado para «Tres»
        e.src.add("d.mp3", meta = meta("Cuatro", album = "")) // sí lo hay
        e.scan()
        assertEquals(3, e.covers.fillMissing())
        assertEquals(listOf("Cuatro", "Dos", "Tres"), e.finder!!.calls.sorted()) // A salió del archivo: no se consulta
        assertEquals("EMBEDDED", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "A"))!!.source)
        assertEquals("ONLINE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "B"))!!.source)
        assertEquals("ONLINE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "", "Cuatro"))!!.source)
        assertEquals("image/jpeg", e.covers.forTrack(e.id("Uno"))!!.mime)
        assertNull(e.covers.forTrack(e.id("Tres")))
        assertNotNull(e.covers.forTrack(e.id("Cuatro")))
        assertEquals(0, e.covers.fillMissing()) // nada pendiente
        assertEquals(CoverCounts(4, 3, 1, 0), e.covers.status().let { CoverCounts(it.albums, it.withCover, it.notFound, it.pending) })
    }

    private data class CoverCounts(val albums: Int, val withCover: Int, val notFound: Int, val pending: Int)

    @Test
    fun `los albumes sin portada se listan con una pista representativa y dejan de salir al ponerla`() = runBlocking<Unit> {
        val e = Env(FakeFinder())
        e.src.add("a1.mp3", meta = meta("Uno", album = "A"))
        e.src.add("a2.mp3", meta = meta("Dos", album = "A"))
        e.src.add("s.mp3", meta = meta("Suelta", album = ""))
        e.scan()
        val missing = e.covers.missing()
        assertEquals(2, missing.size)
        assertEquals(true, missing.all { it.pending }) // aún sin buscar
        assertEquals(e.id("Uno"), missing.single { it.album == "A" }.trackId) // basta una pista del álbum para gestionarlo
        assertEquals("Suelta", missing.single { it.album == "" }.title) // sin álbum la portada es de la pista
        e.covers.assign(e.id("Dos"), png()) // vale para todo el álbum: A sale de la lista
        assertEquals("Suelta", e.covers.missing().single().title)
        e.covers.remove(e.id("Suelta")) // quitada vuelve a salir, ya no como pendiente sino «sin encontrar»
        val a = e.covers.missing().single { it.album == "" }
        assertEquals(false, a.pending)
    }

    @Test
    fun `la portada por pista anula la del album y al quitarla vuelve la del album`() = runBlocking<Unit> {
        val e = Env(FakeFinder(mutableMapOf("Uno" to jpeg(1), "Dos" to jpeg(2))))
        e.src.add("a1.mp3", meta = meta("Uno", album = "A"))
        e.src.add("a2.mp3", meta = meta("Dos", album = "A"))
        e.scan()

        // Por defecto la del álbum: buscar para una pista vale para todas las del álbum.
        assertTrue(e.covers.fetchNow(e.id("Uno")))
        assertEquals("ONLINE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "A"))!!.source)
        assertContentEquals(jpeg(1), e.covers.forTrack(e.id("Dos"))!!.data)

        // Solo esta pista: esa canción muestra la suya y la otra sigue con la del álbum.
        assertTrue(e.covers.fetchNow(e.id("Dos"), trackOnly = true))
        assertContentEquals(jpeg(2), e.covers.forTrack(e.id("Dos"))!!.data)
        assertContentEquals(jpeg(1), e.covers.forTrack(e.id("Uno"))!!.data)

        // Quitada la anulación, la pista vuelve a la portada del álbum (el relleno no la repite).
        e.covers.remove(e.id("Dos"), trackOnly = true)
        assertContentEquals(jpeg(1), e.covers.forTrack(e.id("Dos"))!!.data)
    }

    @Test
    fun `sin red no se recuerda como no existe y se reintenta`() = runBlocking<Unit> {
        val e = Env(FakeFinder(mutableMapOf("Uno" to jpeg())).also { it.offline = true })
        e.src.add("a.mp3", meta = meta("Uno", album = "A"))
        e.scan()
        assertEquals(0, e.covers.fillMissing())
        assertEquals(1, e.covers.status().pending) // nada guardado: ni siquiera como «no encontrada»
        e.finder!!.offline = false
        assertEquals(1, e.covers.fillMissing())
        assertNotNull(e.covers.forTrack(e.id("Uno")))
    }

    @Test
    fun `no encontrada se recuerda 30 dias y la opcion de ajustes la desactiva`() = runBlocking<Unit> {
        val e = Env(FakeFinder())
        e.src.add("a.mp3", meta = meta("Uno", album = "A"))
        e.scan()
        e.app.settings.update(e.app.settings.current.copy(coverAutoFetch = false))
        e.covers.fillMissing()
        assertEquals(emptyList(), e.finder!!.calls) // desactivado: no sale a Internet
        e.app.settings.update(e.app.settings.current.copy(coverAutoFetch = true))
        e.covers.fillMissing()
        e.covers.fillMissing()
        assertEquals(listOf("Uno"), e.finder.calls) // la segunda pasada no vuelve a preguntar
        assertEquals(1, e.covers.status().notFound)
        e.clock.advance(31L * 24 * 3600_000)
        e.covers.fillMissing()
        assertEquals(listOf("Uno", "Uno"), e.finder.calls)
    }

    @Test
    fun `asignar a mano vale para todo el album, valida la imagen y no la pisa el relleno automatico`() = runBlocking<Unit> {
        val e = Env(FakeFinder(mutableMapOf("Uno" to jpeg(9))))
        e.src.add("a1.mp3", meta = meta("Uno", album = "A"))
        e.src.add("a2.mp3", meta = meta("Dos", album = "A"))
        e.src.add("s.mp3", meta = meta("Suelta", album = ""))
        e.scan()
        assertFailsWith<ApiError> { e.covers.assign(e.id("Uno"), "no soy una imagen".toByteArray()) }
        assertFailsWith<ApiError> { e.covers.assign(e.id("Uno"), ByteArray(ImageSniffer.MAX_BYTES + 1) { 0xFF.toByte() }) }
        e.covers.assign(e.id("Uno"), png())
        assertContentEquals(png(), e.covers.forTrack(e.id("Dos"))!!.data) // la otra pista del álbum la comparte
        assertNull(e.covers.forTrack(e.id("Suelta"))) // sin álbum: portada propia de la pista
        e.covers.assign(e.id("Suelta"), png())
        assertNotNull(e.covers.forTrack(e.id("Suelta")))
        e.covers.fillMissing()
        assertEquals(emptyList(), e.finder!!.calls)
        // Quitarla deja «sin portada» y el relleno automático no vuelve a poner otra sola; la búsqueda explícita sí.
        e.covers.remove(e.id("Uno"))
        assertNull(e.covers.forTrack(e.id("Dos")))
        e.covers.fillMissing()
        assertEquals(emptyList(), e.finder.calls)
        assertEquals(true, e.covers.fetchNow(e.id("Uno")))
        assertEquals("ONLINE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "A"))!!.source)
    }

    @Test
    fun `actualizar sin portada vuelve a buscar solo las que no la tienen y no toca las que ya la tenian`() = runBlocking<Unit> {
        val e = Env(FakeFinder(mutableMapOf("Uno" to jpeg(1), "Dos" to jpeg(1))))
        e.src.add("a.mp3", meta = meta("Uno", album = "A"))
        e.src.add("b.mp3", meta = meta("Dos", album = "B"))
        e.src.add("c.mp3", meta = meta("Tres", album = "C"))
        e.scan()
        e.covers.fillMissing() // Uno y Dos encontradas; Tres sin resultado
        assertEquals("ONLINE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "A"))!!.source)
        assertEquals("NONE", e.app.db.covers().get(app.jukebox.covers.CoverKey.of("Artista", "C"))!!.source)
        e.finder!!.answers["Tres"] = jpeg(3) // ahora sí existe
        e.finder.answers["Uno"] = jpeg(2) // versión nueva: no se consulta, ya la tiene
        e.finder.calls.clear()
        e.covers.refreshMissing()
        e.covers.fillMissing()
        assertEquals(listOf("Tres"), e.finder.calls) // solo las sin portada
        assertContentEquals(jpeg(3), e.covers.forTrack(e.id("Tres"))!!.data)
        assertContentEquals(jpeg(1), e.covers.forTrack(e.id("Uno"))!!.data) // la que tenía no se toca
        e.finder.calls.clear()
        e.covers.fillMissing() // la orden se consume: no vuelve a buscar
        assertEquals(emptyList(), e.finder.calls)
    }

    @Test
    fun `sin buscador no se sale a Internet`() = runBlocking<Unit> {
        val e = Env(null)
        e.src.add("a.mp3", meta = meta("Uno", album = "A"))
        e.scan()
        assertEquals(0, e.covers.fillMissing())
        assertFailsWith<ApiError> { e.covers.fetchNow(e.id("Uno")) }
        assertEquals(false, e.covers.status().onlineEnabled)
    }

    @Test
    fun `reconoce el formato por los bytes`() {
        assertEquals("image/jpeg", ImageSniffer.mime(jpeg()))
        assertEquals("image/png", ImageSniffer.mime(png()))
        assertEquals("image/webp", ImageSniffer.mime("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertNull(ImageSniffer.mime("<svg onload=alert(1)>".toByteArray()))
        assertNull(ImageSniffer.mime(ByteArray(0)))
    }

    @Test
    fun `elige el resultado de iTunes - misma canción y artista, ignora ediciones y rechaza otro artista`() {
        fun r(artist: String, track: String, art: String) = Json.parseToJsonElement(
            """{"artistName":"$artist","trackName":"$track","artworkUrl100":"$art"}""",
        ).jsonObject
        val results: List<JsonObject> = listOf(
            r("London Festival Orchestra", "Bohemian Rhapsody", "orquesta"),
            r("Queen", "Bohemian Rhapsody (Remastered 2011)", "remaster"),
            r("Queen", "Bohemian Rhapsody", "original"),
        )
        assertEquals("original", ItunesCoverFinder.pick(results, "Queen", "Bohemian Rhapsody"))
        assertEquals("remaster", ItunesCoverFinder.pick(results.take(2), "Queen", "Bohemian Rhapsody (Remastered)")) // «contiene»
        assertNull(ItunesCoverFinder.pick(results, "Blind Guardian", "Bohemian Rhapsody")) // otro artista
        assertNull(ItunesCoverFinder.pick(results, "Queen", "Innuendo")) // otra canción
    }

    @Test
    fun `HTTP - subir, servir con ETag, 304, 404, limite de tamano y sin sesion`() = testServer(newJukebox()) { app ->
        val src = FakeLibrarySource()
        src.add("a.mp3", meta = meta("Uno", album = "A"))
        src.add("s.mp3", meta = meta("Suelta", album = ""))
        app.scanNow(src)
        val id = app.tracks.search(TrackQuery(q = "Uno"), 0, 1).items.single().id
        val loose = app.tracks.search(TrackQuery(q = "Suelta"), 0, 1).items.single().id
        val cookie = client.adminCookie(app)

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/cover/$id") { fromIp("192.168.1.20") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/api/v1/admin/tracks/$id/cover") { setBody(png()); contentType(ContentType.Image.PNG) }.status)
        assertEquals(HttpStatusCode.NoContent, client.put("/api/v1/admin/tracks/$id/cover") { cookie(cookie); setBody(png()); contentType(ContentType.Image.PNG) }.status)

        val res = client.get("/api/v1/cover/$id") { fromIp("192.168.1.20") }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("image/png", res.headers[HttpHeaders.ContentType])
        assertEquals("nosniff", res.headers["X-Content-Type-Options"])
        assertContentEquals(png(), res.readRawBytes())
        val etag = res.headers[HttpHeaders.ETag]!!
        assertEquals(HttpStatusCode.NotModified, client.get("/api/v1/cover/$id") { fromIp("192.168.1.20"); header(HttpHeaders.IfNoneMatch, etag) }.status)

        // Un archivo que no es imagen o es demasiado grande se rechaza; el límite de 64 KiB solo se relaja en esta ruta.
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v1/admin/tracks/$id/cover") { cookie(cookie); setBody("hola".toByteArray()); contentType(ContentType.Image.PNG) }.status)
        assertEquals(HttpStatusCode.NoContent, client.put("/api/v1/admin/tracks/$loose/cover") { cookie(cookie); setBody(png()); contentType(ContentType.Image.PNG) }.status) // sin álbum: portada de la pista
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/cover/$loose") { fromIp("192.168.1.20") }.status)
        val big = jpeg() + ByteArray(ImageSniffer.MAX_BYTES)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.put("/api/v1/admin/tracks/$id/cover") { cookie(cookie); setBody(big); contentType(ContentType.Image.JPEG) }.status)
        val unlimited = ByteArray(100 * 1024)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/api/v1/admin/library/scan") { cookie(cookie); setBody(unlimited); contentType(ContentType.Application.Json) }.status)

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/admin/tracks/$id/cover") { cookie(cookie) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/cover/$id") { fromIp("192.168.1.20") }.status)
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/admin/tracks/$id/cover/fetch") { cookie(cookie) }.status) // sin buscador

        // La ruta del listado de álbumes sin portada: A acaba de quedarse sin ella (buscada y no encontrada = no pendiente).
        val missing = Json.parseToJsonElement(client.get("/api/v1/admin/covers/missing") { cookie(cookie) }.bodyAsText()).jsonArray
        assertEquals(1, missing.size)
        assertEquals("A", missing[0].jsonObject["album"]!!.jsonPrimitive.content)
        assertEquals(false, missing[0].jsonObject["pending"]!!.jsonPrimitive.boolean)
    }
}
