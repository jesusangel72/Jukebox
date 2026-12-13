package app.jukebox

import app.jukebox.library.BatchTagRequest
import app.jukebox.library.PatchTrack
import app.jukebox.library.TrackQuery
import app.jukebox.themes.ActivateRequest
import app.jukebox.themes.RuleDto
import app.jukebox.themes.ThemeRequest
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VotingApiTest {
    private fun err(body: kotlinx.serialization.json.JsonObject) = body["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    @Test
    fun `flujo HTTP - catalogo, voto con clave de idempotencia, 429 con Retry-After, cola publica y administracion`() = testServer { app ->
        val src = FakeLibrarySource()
        for (i in 1..6) src.add("t/$i.mp3", meta = meta("Tema 0$i", "Artista $i"))
        app.scanNow(src)
        val theme = app.themes.create(ThemeRequest("Todo", rules = listOf(RuleDto("INCLUDE", "ALL_LIBRARY")))).id
        val cookie = client.adminCookie(app)

        // Sin sesión: el catálogo y el voto responden con códigos estables.
        assertEquals("SESSION_INACTIVE", err(client.get("/api/v1/sessions/current/tracks") { fromIp("192.168.1.20") }.bodyJson()))
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/votes") { fromIp("192.168.1.20"); json("""{"trackId":1}""") }.status)
        assertEquals(null, client.get("/api/v1/session") { fromIp("192.168.1.20") }.bodyJson()["musicSession"])

        val hash = app.themes.preview(theme, "VOTABLE", 0, 1).previewHash
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/admin/sessions/activate") { cookie(cookie); json("""{"themeId":$theme,"previewHash":"$hash"}""") }.status)
        app.settings.update(app.settings.current.copy(autofill = false))
        assertEquals(HttpStatusCode.Created, client.post("/api/v1/admin/queue") { cookie(cookie); json("""{"trackId":${app.tracks.search(TrackQuery(q = "Tema 06"), 0, 1).items.single().id},"mode":"NOW","confirm":true}""") }.status)

        val a = "192.168.1.21"
        val session = client.get("/api/v1/session") { fromIp(a) }.bodyJson()
        assertEquals("Todo", session["musicSession"]!!.jsonObject["themeName"]!!.jsonPrimitive.content)
        assertEquals(0, session["client"]!!.jsonObject["cooldown"]!!.jsonObject["remainingMs"]!!.jsonPrimitive.int)

        val catalog = client.get("/api/v1/sessions/current/tracks?q=tema&pageSize=3") { fromIp(a) }.bodyJson()
        assertEquals(6, catalog["total"]!!.jsonPrimitive.int)
        assertEquals(3, catalog["items"]!!.jsonArray.size)
        val item = catalog["items"]!!.jsonArray.first().jsonObject
        assertEquals("VOTABLE", item["voteState"]!!.jsonPrimitive.content)
        val id = item["id"]!!.jsonPrimitive.content

        // Voto con clave: el reintento devuelve el original y no vota otra vez.
        val vote = client.post("/api/v1/votes") { fromIp(a); header("Idempotency-Key", "abc"); json("""{"trackId":$id}""") }
        assertEquals(HttpStatusCode.OK, vote.status)
        val body = vote.bodyJson()
        assertEquals(600_000, body["cooldown"]!!.jsonObject["remainingMs"]!!.jsonPrimitive.int)
        assertEquals(1, body["score"]!!.jsonPrimitive.int)
        val retry = client.post("/api/v1/votes") { fromIp(a); header("Idempotency-Key", "abc"); json("""{"trackId":$id}""") }.bodyJson()
        assertTrue(retry["replayed"]!!.jsonPrimitive.content.toBoolean())

        // Otro voto antes de tiempo: 429, código estable, tiempo restante en cuerpo y cabecera.
        val other = app.tracks.search(TrackQuery(q = "Tema 02"), 0, 1).items.single().id
        val blocked = client.post("/api/v1/votes") { fromIp(a); json("""{"trackId":$other}""") }
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertEquals("COOLDOWN_ACTIVE", err(blocked.bodyJson()))
        assertTrue(blocked.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..600)
        assertTrue(blocked.bodyJson()["error"]!!.jsonObject["retryAfterMs"]!!.jsonPrimitive.int > 0)
        assertEquals("COOLDOWN_ACTIVE", err(client.post("/api/v1/votes") { fromIp(a); json("""{"trackId":$id}""") }.bodyJson())) // la misma pista tampoco salta el intervalo

        // Otro cliente (otra IP) vota sin que le afecte el intervalo de éste.
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/votes") { fromIp("192.168.1.22"); json("""{"trackId":$id}""") }.status)
        val queue = client.get("/api/v1/queue") { fromIp(a) }.bodyJson()
        assertEquals("Tema 06", queue["current"]!!.jsonObject["track"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals(2, queue["pending"]!!.jsonArray.single().jsonObject["score"]!!.jsonPrimitive.int)
        assertFalse(queue.toString().contains("entryId"), "la cola pública no expone ids internos")
        assertTrue(client.get("/api/v1/state") { fromIp(a) }.bodyJson().containsKey("queue"))

        // Administración: configuración validada y cola con ids.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/queue").status)
        val adminQueue = client.get("/api/v1/admin/queue") { cookie(cookie) }.bodyJson()
        assertTrue(adminQueue["state"]!!.jsonObject["current"]!!.jsonObject.containsKey("entryId"))
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v1/admin/settings") { cookie(cookie); json("""{"voteIntervalMs":-5}""") }.status)
        assertEquals(HttpStatusCode.OK, client.put("/api/v1/admin/settings") { cookie(cookie); json("""{"voteIntervalMs":60000,"showScores":false,"autofill":false}""") }.status)
        assertFalse(client.get("/api/v1/queue") { fromIp(a) }.bodyText().contains("\"score\""), "con showScores=false el servidor omite las puntuaciones")
        assertEquals("CONFIRMATION_REQUIRED", err(client.post("/api/v1/admin/queue") { cookie(cookie); json("""{"trackId":$other,"mode":"NOW"}""") }.bodyJson()))
        assertEquals("NOT_REMOVABLE", err(client.delete("/api/v1/admin/queue/${adminQueue["state"]!!.jsonObject["current"]!!.jsonObject["entryId"]!!.jsonPrimitive.content}") { cookie(cookie) }.bodyJson()))
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/admin/playback/skip") { cookie(cookie) }.status)
        assertTrue(client.get("/api/v1/admin/tracks/$other/playability") { cookie(cookie) }.bodyJson()["playable"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `etiquetas publicas - solo categorias publicas, con recuento del catalogo actual`() = testServer { app ->
        val src = FakeLibrarySource()
        src.add("t/1.mp3", meta = meta("Uno", genre = "Rock", year = 1985))
        src.add("t/2.mp3", meta = meta("Dos", genre = "Rock", year = 1985))
        src.add("t/3.mp3", meta = meta("Tres", genre = "Pop", year = 1999))
        app.scanNow(src)
        val ip = "192.168.1.20"
        assertEquals("SESSION_INACTIVE", err(client.get("/api/v1/tags") { fromIp(ip) }.bodyJson()))

        val fiesta = app.tags.create("Fiesta", "OCCASION", null, null, null).id // categoría no pública por defecto
        app.tracks.batchTags(BatchTagRequest(trackIds = listOf(app.tracks.search(TrackQuery(q = "Uno"), 0, 1).items.single().id), add = listOf(fiesta)))
        val theme = app.themes.create(ThemeRequest("Todo", rules = listOf(RuleDto("INCLUDE", "ALL_LIBRARY")))).id
        app.sessions.activate(ActivateRequest(theme, app.themes.preview(theme, "VOTABLE", 0, 1).previewHash))

        val first = client.get("/api/v1/tags") { fromIp(ip) }.bodyText().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonArray }
        val summary = first.map { it.jsonObject.let { t -> "${t["category"]!!.jsonPrimitive.content}/${t["name"]!!.jsonPrimitive.content}=${t["trackCount"]!!.jsonPrimitive.int}" } }
        assertEquals(listOf("GENRE/Pop=1", "GENRE/Rock=2", "DECADE/1980s=2", "DECADE/1990s=1"), summary)

        // El recuento sigue al catálogo: bloquear una pista la saca de la cuenta; las categorías públicas se configuran en ajustes.
        app.tracks.patch(app.tracks.search(TrackQuery(q = "Dos"), 0, 1).items.single().id, PatchTrack(blocked = true))
        assertTrue(client.get("/api/v1/tags") { fromIp(ip) }.bodyText().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonArray }.any { it.jsonObject["name"]!!.jsonPrimitive.content == "Rock" && it.jsonObject["trackCount"]!!.jsonPrimitive.int == 1 })
        app.settings.update(app.settings.current.copy(publicFilterCategories = listOf("OCCASION")))
        assertEquals(listOf("Fiesta"), client.get("/api/v1/tags") { fromIp(ip) }.bodyText().let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonArray }.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }
}
