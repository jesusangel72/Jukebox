package app.jukebox

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.serialization.json.jsonPrimitive

class PlaybackApiTest {
    @Test
    fun `estado publico del reproductor y ordenes de administracion`() = testServer { app ->
        val ip = "192.168.1.30"
        // Sin sesión y sin permiso: el estado es público, las órdenes no.
        assertEquals("STOPPED", client.get("/api/v1/playback") { fromIp(ip) }.bodyJson()["status"]!!.jsonPrimitive.content)
        for (action in listOf("pause", "resume", "stop", "skip")) {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/admin/playback/$action").status, action)
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/playback").status)

        val cookie = client.adminCookie(app)
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/admin/playback/resume") { cookie(cookie) }.status)
        assertEquals("IDLE", client.get("/api/v1/playback") { fromIp(ip) }.bodyJson()["status"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/admin/playback/pause") { cookie(cookie) }.status)
        assertEquals("PAUSED", client.get("/api/v1/admin/playback") { cookie(cookie) }.bodyJson()["status"]!!.jsonPrimitive.content)
        assertEquals("PAUSED", client.get("/api/v1/state") { fromIp(ip) }.bodyJson()["playback"]!!.let { (it as kotlinx.serialization.json.JsonObject)["status"]!!.jsonPrimitive.content })
        assertFalse(client.get("/api/v1/playback") { fromIp(ip) }.bodyText().contains("alert"))
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/admin/playback/stop") { cookie(cookie) }.status)
        assertEquals("STOPPED", client.get("/api/v1/playback") { fromIp(ip) }.bodyJson()["status"]!!.jsonPrimitive.content)
    }
}
