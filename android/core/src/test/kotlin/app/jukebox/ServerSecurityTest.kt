package app.jukebox

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ServerSecurityTest {
    /** Rutas hoja (método + ruta con parámetros sustituidos) del árbol de Ktor. */
    private fun leafRoutes(root: Route): List<Pair<HttpMethod, String>> {
        val out = mutableListOf<Pair<HttpMethod, String>>()
        fun walk(r: Route) {
            if (r.children.none()) {
                val text = r.toString()
                val method = Regex("""\(method:(\w+)\)""").find(text)?.groupValues?.get(1)?.let(HttpMethod::parse) ?: HttpMethod.Get
                val path = text.replace(Regex("""/?\((method|header|param)[^)]*\)"""), "").replace(Regex("""\{[^}]*\}"""), "1").ifEmpty { "/" }
                out += method to path
            } else r.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    @Test
    // El recorrido hace 2 peticiones por ruta desde una sola IP: se sube la ráfaga para no mezclar este test con el límite de ritmo.
    fun `ninguna ruta de administracion responde sin credenciales`() = testServer(newJukebox(limits = ServerLimits(requestBurst = 10_000))) { app ->
        startApplication()
        val adminLeaves = leafRoutes(application.routing { })
            .filter { (_, p) -> p.startsWith("/api/v1/admin") && !p.endsWith("/ws") }
        assertTrue(adminLeaves.size >= 5, "el recorrido del router no encontró las rutas admin: $adminLeaves de ${leafRoutes(application.routing { })} // ${application.routing { }.children.toList()}")

        for ((method, path) in adminLeaves) {
            for (cookie in listOf(null, "admin_session=falsa")) {
                val r = client.request(path) {
                    this.method = method
                    cookie?.let { header(HttpHeaders.Cookie, it) }
                    if (method != HttpMethod.Get) json("{}")
                }
                assertEquals(HttpStatusCode.Unauthorized, r.status, "$method $path con cookie=$cookie")
                assertEquals("UNAUTHENTICATED", r.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `alta, login, cookie segura y logout`() = testServer { app ->
        val code = app.adminAuth.setupCode.value!!
        assertEquals(8, code.length)

        val bad = client.post("/api/v1/auth/setup") { json("""{"code":"00000000","password":"$PASSWORD"}""") }
        assertEquals(HttpStatusCode.Unauthorized, bad.status)
        val weak = client.post("/api/v1/auth/setup") { json("""{"code":"$code","password":"corta"}""") }
        assertEquals("VALIDATION_ERROR", weak.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/auth/setup") { json("""{"code":"$code","password":"$PASSWORD"}""") }.status)
        assertEquals(null, app.adminAuth.setupCode.value, "el código es de un solo uso")
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/auth/setup") { json("""{"code":"$code","password":"$PASSWORD"}""") }.status)

        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/auth/login") { json("""{"password":"incorrecta!!"}""") }.status)
        val ok = client.post("/api/v1/auth/login") { json("""{"password":"$PASSWORD"}""") }
        assertEquals(HttpStatusCode.OK, ok.status)
        val setCookie = ok.headers[HttpHeaders.SetCookie]!!
        assertTrue("HttpOnly" in setCookie && "SameSite=Strict" in setCookie, setCookie)
        val cookie = setCookie.substringBefore(';')

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/me") { cookie(cookie) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/status") { cookie(cookie) }.status)

        // El token no está en la base de datos, solo su hash.
        val token = cookie.substringAfter('=')
        assertTrue(app.db.adminAuth().session(token) == null)

        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/admin/logout") { cookie(cookie) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/me") { cookie(cookie) }.status)

        val actions = app.db.audit().page(50, 0).map { it.action }
        assertTrue(listOf("ADMIN_SETUP_FAILED", "ADMIN_PASSWORD_SET", "ADMIN_LOGIN_FAILED", "ADMIN_LOGIN", "ADMIN_LOGOUT").all { it in actions }, "$actions")
    }

    @Test
    fun `las sesiones caducan por inactividad y por antiguedad`() {
        val clock = FakeClock()
        testServer(newJukebox(clock)) { app ->
            val cookie = client.adminCookie(app)
            clock.advance(3_600_000) // 1 h: sigue vigente y se renueva el uso
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/me") { cookie(cookie) }.status)
            clock.advance(2 * 3_600_000 + 1) // más de 2 h sin uso
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/me") { cookie(cookie) }.status)
        }
        val clock2 = FakeClock()
        testServer(newJukebox(clock2)) { app ->
            val cookie = client.adminCookie(app)
            repeat(13) { // uso constante cada hora, pero pasa el límite absoluto de 12 h
                clock2.advance(3_600_000)
                client.get("/api/v1/admin/me") { cookie(cookie) }
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/me") { cookie(cookie) }.status)
        }
    }

    @Test
    fun `la fuerza bruta de login se bloquea con 429 y Retry-After`() = testServer { app ->
        client.adminCookie(app)
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/auth/login") { fromIp("192.168.1.50"); json("""{"password":"mala contraseña"}""") }.status) }
        val blocked = client.post("/api/v1/auth/login") { fromIp("192.168.1.50"); json("""{"password":"$PASSWORD"}""") }
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertTrue(blocked.headers[HttpHeaders.RetryAfter]!!.toInt() > 0)
        assertEquals("RATE_LIMITED", blocked.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        // Otra IP no está bloqueada.
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/auth/login") { fromIp("192.168.1.51"); json("""{"password":"$PASSWORD"}""") }.status)
    }

    @Test
    fun `solo se atiende IPv4 privada o loopback`() = testServer {
        for (ip in listOf("8.8.8.8", "172.32.0.1", "::1", "fe80::1", "192.169.0.1")) {
            val r = client.get("/api/v1/health") { fromIp(ip) }
            assertEquals(HttpStatusCode.Forbidden, r.status, ip)
            assertEquals("NETWORK_NOT_ALLOWED", r.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        }
        for (ip in listOf("10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.43.7", "127.0.0.1")) {
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/health") { fromIp(ip) }.status, ip)
        }
        assertEquals(HttpStatusCode.Forbidden, client.get("/") { fromIp("8.8.8.8") }.status, "tampoco se sirve la web")
    }

    @Test
    fun `Origin distinto del Host se rechaza`() = testServer {
        val host = "jukebox.lan:8080"
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/auth/login") { header(HttpHeaders.Host, host); header(HttpHeaders.Origin, "http://evil.example"); json("""{"password":"x"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/health") { header(HttpHeaders.Origin, "null") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/health") { header(HttpHeaders.Host, host); header(HttpHeaders.Origin, "http://$host") }.status)
    }

    @Test
    fun `limite de tasa por IP, con loopback exento`() = testServer(newJukebox(limits = ServerLimits(requestBurst = 5, requestsPerSec = 0.01))) {
        repeat(5) { assertEquals(HttpStatusCode.OK, client.get("/api/v1/health") { fromIp("192.168.1.77") }.status) }
        val r = client.get("/api/v1/health") { fromIp("192.168.1.77") }
        assertEquals(HttpStatusCode.TooManyRequests, r.status)
        assertEquals("RATE_LIMITED", r.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/health") { fromIp("192.168.1.78") }.status)
        repeat(20) { assertEquals(HttpStatusCode.OK, client.get("/api/v1/health") { fromIp("127.0.0.1") }.status) }
    }

    @Test
    fun `cuerpos invalidos y errores usan el sobre estable`() = testServer(newJukebox(limits = ServerLimits(maxBodyBytes = 1024))) {
        val big = client.post("/api/v1/auth/login") { json("""{"password":"${"a".repeat(2000)}"}""") }
        assertEquals(HttpStatusCode.PayloadTooLarge, big.status)
        assertEquals("PAYLOAD_TOO_LARGE", big.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)

        val malformed = client.post("/api/v1/auth/login") { json("{no es json") }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals("BAD_REQUEST", malformed.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)

        val form = client.post("/api/v1/auth/login") { contentType(ContentType.Text.Plain); setBody("password=x") }
        assertEquals(HttpStatusCode.BadRequest, form.status, "un cuerpo que no es JSON no se acepta")

        val nf = client.get("/api/v1/no-existe")
        assertEquals(HttpStatusCode.NotFound, nf.status)
        assertEquals("NOT_FOUND", nf.bodyJson()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertFalse(client.get("/ruta-spa").bodyText().contains("error"), "fuera de /api sirve la SPA")
    }
}
