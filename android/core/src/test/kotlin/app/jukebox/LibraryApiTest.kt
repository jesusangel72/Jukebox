package app.jukebox

import app.jukebox.library.DirectoryLibrarySource
import app.jukebox.library.TrackQuery
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.http.HttpStatusCode
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LibraryApiTest {
    @Test
    fun `flujo completo por HTTP - escanear una carpeta, buscar, etiquetar en lote, editar y detectar desaparecidas`() = testServer { app ->
        val dir = Files.createTempDirectory("musica").toFile().apply { deleteOnExit() }
        fun song(name: String) = File(dir, name).apply { parentFile.mkdirs(); writeBytes(ByteArray(3_000) { (name.hashCode() + it).toByte() }) }
        song("Queen - Bohemian Rhapsody (1975).mp3")
        song("Rock/Los Lobos - La Bamba (1987).flac")
        song("Pop/04 - Diva - Éxito (1999).m4a")
        song("notas.txt") // no es audio
        val cookie = client.adminCookie(app)

        suspend fun scanState() = client.get("/api/v1/admin/library/scan") { cookie(cookie) }.bodyJson()["state"]!!.jsonPrimitive.content
        suspend fun scanAndWait() {
            assertEquals(HttpStatusCode.Accepted, client.post("/api/v1/admin/library/scan") { cookie(cookie); json("{}") }.status)
            withTimeout(10_000) { while (scanState() == "RUNNING") delay(20) }
        }

        // Sin carpeta configurada no se puede escanear.
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/admin/library/scan") { cookie(cookie); json("{}") }.status)
        app.librarySource = DirectoryLibrarySource(dir)
        scanAndWait()
        val scan = client.get("/api/v1/admin/library/scan") { cookie(cookie) }.bodyJson()
        assertEquals("DONE", scan["state"]!!.jsonPrimitive.content)
        assertEquals(3, scan["added"]!!.jsonPrimitive.int)

        val list = client.get("/api/v1/admin/tracks?q=bamba") { cookie(cookie) }.bodyJson()
        assertEquals(1, list["total"]!!.jsonPrimitive.int)
        val track = list["items"]!!.jsonArray.single().jsonObject
        assertEquals("Los Lobos", track["artist"]!!.jsonPrimitive.content)
        assertEquals("1980s", track["tags"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        val id = track["id"]!!.jsonPrimitive.content

        val tag = client.post("/api/v1/admin/tags") { cookie(cookie); json("""{"name":"Fiesta","category":"OCCASION","color":"#ff8800"}""") }
        assertEquals(HttpStatusCode.Created, tag.status)
        val tagId = tag.bodyJson()["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/admin/tags") { cookie(cookie); json("""{"name":" fiesta ","category":"OCCASION"}""") }.status)

        val batch = client.post("/api/v1/admin/tracks/batch/tags") { cookie(cookie); json("""{"filter":{"q":""},"add":[$tagId]}""") }
        assertEquals(3, batch.bodyJson()["affected"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.OK, client.patch("/api/v1/admin/tracks/$id") { cookie(cookie); json("""{"releaseYearManual":1988}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.patch("/api/v1/admin/tracks/$id") { cookie(cookie); json("""{"releaseYearManual":3000}""") }.status)

        val filtered = client.get("/api/v1/admin/tracks?tag=$tagId&pageSize=2&page=1") { cookie(cookie) }.bodyJson()
        assertEquals(3, filtered["total"]!!.jsonPrimitive.int)
        assertEquals(1, filtered["items"]!!.jsonArray.size)

        assertEquals(HttpStatusCode.OK, client.put("/api/v1/admin/tags/$tagId") { cookie(cookie); json("""{"name":"Fiesta grande","description":"x"}""") }.status)
        val tags = Json.parseToJsonElement(client.get("/api/v1/admin/tags") { cookie(cookie) }.bodyText()) as JsonArray
        assertTrue(tags.any { it.jsonObject["name"]!!.jsonPrimitive.content == "Fiesta grande" && it.jsonObject["trackCount"]!!.jsonPrimitive.int == 3 })

        // Se borra un archivo y se reescanea: aparece entre las desaparecidas, con sus etiquetas.
        File(dir, "Queen - Bohemian Rhapsody (1975).mp3").delete()
        scanAndWait()
        val missing = Json.parseToJsonElement(client.get("/api/v1/admin/library/missing") { cookie(cookie) }.bodyText()).jsonArray
        assertEquals(1, missing.size)
        assertEquals("Bohemian Rhapsody", missing.single().jsonObject["track"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals(2, client.get("/api/v1/admin/library") { cookie(cookie) }.bodyJson()["available"]!!.jsonPrimitive.int)
    }

    @Test
    fun `borrar archivos en lote - quita los ficheros, marca las pistas desaparecidas y valida la selección`() = testServer(newJukebox()) { app ->
        val src = FakeLibrarySource()
        src.add("a.mp3", meta = meta("Uno", album = "A"))
        src.add("b.mp3", meta = meta("Dos", album = "A"))
        src.add("c.mp3", meta = meta("Tres", album = "B"))
        app.scanNow(src)
        app.librarySource = src
        val cookie = client.adminCookie(app)
        suspend fun id(title: String) = app.tracks.search(TrackQuery(q = title), 0, 1).items.single().id
        val ids = listOf(id("Uno"), id("Dos"), id("Tres"))

        // Una pista inexistente invalida el lote entero: no se toca ningún archivo.
        val bad = client.post("/api/v1/admin/tracks/batch/delete-files") { cookie(cookie); json("""{"trackIds":[${ids[0]},99999]}""") }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals(3, src.files.size)

        val res = client.post("/api/v1/admin/tracks/batch/delete-files") { cookie(cookie); json("""{"trackIds":[${ids.joinToString(",")}]}""") }.bodyJson()
        assertEquals(3, res["deleted"]!!.jsonPrimitive.int)
        assertEquals(0, res["failed"]!!.jsonPrimitive.int)
        assertEquals(0, src.files.size) // los archivos desaparecieron del almacenamiento
        assertEquals(0, client.get("/api/v1/admin/library") { cookie(cookie) }.bodyJson()["available"]!!.jsonPrimitive.int)

        // Repetir sobre lo ya borrado: no hay nada que eliminar, pero las pistas siguen desaparecidas.
        val again = client.post("/api/v1/admin/tracks/batch/delete-files") { cookie(cookie); json("""{"trackIds":[${ids.joinToString(",")}]}""") }.bodyJson()
        assertEquals(0, again["deleted"]!!.jsonPrimitive.int)
        assertEquals(3, again["absent"]!!.jsonPrimitive.int)
    }
}
