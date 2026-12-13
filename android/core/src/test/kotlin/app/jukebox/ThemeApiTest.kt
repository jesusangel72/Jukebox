package app.jukebox

import app.jukebox.library.TrackQuery
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ThemeApiTest {
    private val base = "/api/v1/admin"

    @Test
    fun `flujo HTTP - crear tematica, reglas, overrides, vista previa, activar y ver la sesion desde un cliente publico`() = testServer { app ->
        val src = FakeLibrarySource()
        for (i in 1..5) src.add("a/$i.mp3", meta = meta("Ochenta $i", year = 1985, genre = "Rock"))
        for (i in 1..3) src.add("b/$i.mp3", meta = meta("Noventa $i", year = 1995, genre = "Pop"))
        app.scanNow(src)
        val cookie = client.adminCookie(app)
        val d80 = app.tags.list().first { it.name == "1980s" }.id

        // Sin sesión de administrador nada de esto es accesible, ni lo que cambia el estado ni lo que lo lee.
        assertEquals(HttpStatusCode.Unauthorized, client.get("$base/themes").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("$base/themes") { json("""{"name":"x"}""") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("$base/sessions/activate") { json("""{"themeId":1,"previewHash":"x"}""") }.status)

        val created = client.post("$base/themes") { cookie(cookie); json("""{"name":"Ochentas","description":"Años 80","matchMode":"ANY"}""") }
        assertEquals(HttpStatusCode.Created, created.status)
        val id = created.bodyJson()["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.Conflict, client.post("$base/themes") { cookie(cookie); json("""{"name":" OCHENTAS "}""") }.status)

        // Vacía: no se puede activar.
        val empty = client.get("$base/themes/$id/preview") { cookie(cookie) }.bodyJson()
        assertEquals(0, empty["total"]!!.jsonPrimitive.int)
        val refused = client.post("$base/sessions/activate") { cookie(cookie); json("""{"themeId":$id,"previewHash":"${empty["previewHash"]!!.jsonPrimitive.content}"}""") }
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("THEME_CATALOG_EMPTY", refused.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)

        assertEquals(HttpStatusCode.OK, client.put("$base/themes/$id/rules") { cookie(cookie); json("""{"rules":[{"mode":"INCLUDE","type":"TAG","tagId":$d80}]}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("$base/themes/$id/rules") { cookie(cookie); json("""{"rules":[{"mode":"INCLUDE","type":"MAGIA"}]}""") }.status)
        val noventa = app.tracks.search(TrackQuery(q = "Noventa 1"), 0, 5).items.single().id
        assertEquals(HttpStatusCode.NoContent, client.put("$base/themes/$id/overrides/$noventa") { cookie(cookie); json("""{"action":"INCLUDE"}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("$base/themes/$id/overrides/$noventa") { cookie(cookie); json("""{"action":"TALVEZ"}""") }.status)

        val preview = client.get("$base/themes/$id/preview?pageSize=3") { cookie(cookie) }.bodyJson()
        assertEquals(6, preview["total"]!!.jsonPrimitive.int)
        assertEquals(5, preview["breakdown"]!!.jsonObject["rule"]!!.jsonPrimitive.int)
        assertEquals(1, preview["breakdown"]!!.jsonObject["include"]!!.jsonPrimitive.int)
        assertEquals(3, preview["items"]!!.jsonObject["items"]!!.jsonArray.size)
        assertTrue(preview["warnings"]!!.jsonArray.any { it.jsonObject["code"]!!.jsonPrimitive.content == "CATALOG_SMALL" })
        assertEquals(HttpStatusCode.BadRequest, client.get("$base/themes/$id/preview?view=NOPE") { cookie(cookie) }.status)

        // Hash viejo → PREVIEW_STALE; con el hash vigente se activa.
        val stale = client.post("$base/sessions/activate") { cookie(cookie); json("""{"themeId":$id,"previewHash":"viejo"}""") }
        assertEquals("PREVIEW_STALE", stale.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        val activated = client.post("$base/sessions/activate") {
            cookie(cookie)
            json("""{"themeId":$id,"previewHash":"${preview["previewHash"]!!.jsonPrimitive.content}","transition":{"current":"FINISH_CURRENT","adminEntries":"CLEAR"}}""")
        }
        assertEquals(HttpStatusCode.OK, activated.status)
        assertEquals(6, activated.bodyJson()["votable"]!!.jsonPrimitive.int)

        // Cliente público: ve el nombre de la fiesta, nunca las reglas ni la biblioteca.
        val publicSession = client.get("/api/v1/sessions/current").bodyJson()
        assertEquals("Ochentas", publicSession["musicSession"]!!.jsonObject["themeName"]!!.jsonPrimitive.content)
        val state = client.get("/api/v1/state").bodyJson()
        assertEquals("Ochentas", state["session"]!!.jsonObject["musicSession"]!!.jsonObject["themeName"]!!.jsonPrimitive.content)
        assertFalse(client.get("/api/v1/state").bodyText().contains("rules"))
        assertEquals(HttpStatusCode.Unauthorized, client.get("$base/sessions/current").status)

        // Cambio en caliente: la acción rápida excluye una pista y recalcula en la misma transacción.
        val ochenta = app.tracks.search(TrackQuery(q = "Ochenta 1"), 0, 5).items.single().id
        assertEquals(HttpStatusCode.NoContent, client.put("$base/themes/$id/overrides/$ochenta?apply=true") { cookie(cookie); json("""{"action":"EXCLUDE"}""") }.status)
        val current = client.get("$base/sessions/current") { cookie(cookie) }.bodyJson()
        assertEquals(5, current["session"]!!.jsonObject["votable"]!!.jsonPrimitive.int)
        assertEquals(2, current["session"]!!.jsonObject["catalogVersion"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.NoContent, client.delete("$base/themes/$id/overrides/$ochenta?apply=true") { cookie(cookie) }.status)
        assertEquals(6, client.get("$base/sessions/current") { cookie(cookie) }.bodyJson()["session"]!!.jsonObject["votable"]!!.jsonPrimitive.int)

        assertEquals(HttpStatusCode.NoContent, client.post("$base/sessions/end") { cookie(cookie); json("{}") }.status)
        assertEquals(JsonNull, client.get("/api/v1/sessions/current").bodyJson()["musicSession"])
        assertEquals(HttpStatusCode.Conflict, client.post("$base/sessions/end") { cookie(cookie); json("{}") }.status)
        val history = client.get("$base/sessions") { cookie(cookie) }.bodyJson()
        assertEquals(1, history["total"]!!.jsonPrimitive.int)
        assertEquals("MANUAL", history["items"]!!.jsonArray.single().jsonObject["endReason"]!!.jsonPrimitive.content)
        assertNull(app.sessions.current())
    }
}
