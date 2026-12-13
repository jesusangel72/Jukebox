package app.jukebox

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminAccountTest {
    @Test
    fun `cambiar la contrasena exige la actual y revoca las otras sesiones`() = testServer { app ->
        val a = client.adminCookie(app)
        val b = client.post("/api/v1/auth/login") { json("""{"password":"$PASSWORD"}""") }.headers[HttpHeaders.SetCookie]!!.substringBefore(';')

        val wrong = client.post("/api/v1/admin/password") { cookie(a); json("""{"current":"incorrecta!!","password":"nueva contrasena larga"}""") }
        assertEquals(HttpStatusCode.Forbidden, wrong.status)
        val weak = client.post("/api/v1/admin/password") { cookie(a); json("""{"current":"$PASSWORD","password":"corta"}""") }
        assertEquals(HttpStatusCode.BadRequest, weak.status)

        val ok = client.post("/api/v1/admin/password") { cookie(a); json("""{"current":"$PASSWORD","password":"nueva contrasena larga"}""") }
        assertEquals(HttpStatusCode.NoContent, ok.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/me") { cookie(a) }.status, "la sesión que cambia la contraseña sigue")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/me") { cookie(b) }.status, "las demás se revocan")
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/auth/login") { json("""{"password":"$PASSWORD"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/auth/login") { json("""{"password":"nueva contrasena larga"}""") }.status)
    }

    @Test
    fun `la copia de seguridad es una base SQLite`() = testServer { app ->
        val c = client.adminCookie(app)
        val r = client.get("/api/v1/admin/backup") { cookie(c) }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment; filename=\"jukebox-"))
        assertEquals("SQLite format 3", String(r.readRawBytes().copyOf(15), Charsets.US_ASCII))
    }
}
