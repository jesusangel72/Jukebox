package app.jukebox

import androidx.room.Room
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.configure
import app.jukebox.server.AssetSource
import app.jukebox.server.ClientIpResolver
import app.jukebox.server.jukeboxModule
import app.jukebox.time.Clock
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class FakeClock(var now: Long = 1_000_000_000L) : Clock {
    override fun nowMs() = now
    fun advance(ms: Long) { now += ms }
}

const val DEFAULT_IP = "192.168.1.10"
const val IP_HEADER = "X-Test-Ip"
const val PASSWORD = "correct horse battery"

fun newDb(): AppDatabase {
    val file = Files.createTempFile("jukebox", ".db").toFile().apply { deleteOnExit() }
    return Room.databaseBuilder<AppDatabase>(file.absolutePath).configure()
}

fun newJukebox(
    clock: Clock = FakeClock(),
    limits: ServerLimits = ServerLimits(),
    db: AppDatabase = newDb(),
    coverFinder: app.jukebox.covers.CoverFinder? = null,
    metadataFinder: app.jukebox.metadata.MetadataFinder? = null,
) = Jukebox(db, clock, limits, authIterations = 1_000, coverFinder = coverFinder, metadataFinder = metadataFinder)

val testAssets = AssetSource { p -> if (p == "index.html") ByteArrayInputStream("<h1>jukebox</h1>".toByteArray()) else null }

/** Servidor de pruebas con IP de cliente simulada mediante la cabecera [IP_HEADER]. */
fun testServer(
    app: Jukebox = newJukebox(),
    block: suspend ApplicationTestBuilder.(Jukebox) -> Unit,
) = testApplication {
    application {
        jukeboxModule(app, testAssets) { call -> call.request.headers[IP_HEADER] ?: DEFAULT_IP }
    }
    app.start()
    block(app)
}

fun HttpRequestBuilder.fromIp(ip: String) = header(IP_HEADER, ip)

fun HttpRequestBuilder.json(body: String) {
    contentType(ContentType.Application.Json)
    setBody(body)
}

fun HttpRequestBuilder.cookie(value: String) = header(HttpHeaders.Cookie, value)

suspend fun HttpResponse.bodyJson(): JsonObject = Json.parseToJsonElement(bodyText()).jsonObject

suspend fun HttpResponse.bodyText(): String = bodyAsText()

/** Hace el alta de administrador y el login; devuelve el valor de la cabecera Cookie a reenviar. */
suspend fun HttpClient.adminCookie(app: Jukebox, ip: String = DEFAULT_IP): String {
    val code = app.adminAuth.setupCode.value ?: error("ya hay contraseña")
    post("/api/v1/auth/setup") { fromIp(ip); json("""{"code":"$code","password":"$PASSWORD"}""") }
    val login = post("/api/v1/auth/login") { fromIp(ip); json("""{"password":"$PASSWORD"}""") }
    return login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
}
