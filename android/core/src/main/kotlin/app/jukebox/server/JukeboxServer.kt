package app.jukebox.server

import app.jukebox.ApiJson
import app.jukebox.Jukebox
import app.jukebox.covers.ImageSniffer
import app.jukebox.errors.ApiError
import app.jukebox.errors.ErrorBody
import app.jukebox.errors.ErrorEnvelope
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.defaultForFilePath
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

@Serializable
data class Health(val status: String, val db: String)

/**
 * Ensambla la aplicación Ktor sobre el dominio. No conoce Android: recibe el dominio y el origen de estáticos.
 * Todo lo administrativo vive bajo /api/v1/admin (ver [adminRoutes]); lo demás de /api/v1 es público.
 */
fun Application.jukeboxModule(
    app: Jukebox,
    assets: AssetSource,
    ipResolver: ClientIpResolver = ClientIpResolver.Remote,
) {
    install(ContentNegotiation) { json(ApiJson) }
    install(StatusPages) {
        exception<ApiError> { call, e -> call.respondError(e) }
        exception<PayloadTooLargeException> { call, _ -> call.respondError(ApiError("PAYLOAD_TOO_LARGE", 413, "Cuerpo demasiado grande")) }
        exception<BadRequestException> { call, _ -> call.respondError(ApiError.badRequest()) }
        exception<ContentTransformationException> { call, _ -> call.respondError(ApiError.badRequest()) }
        exception<SerializationException> { call, _ -> call.respondError(ApiError.badRequest()) }
        exception<NotFoundException> { call, _ -> call.respondError(ApiError.notFound()) }
        exception<Throwable> { call, e ->
            if (e is CancellationException) throw e
            call.application.environment.log.error("Error no controlado en ${call.request.path()}", e)
            call.respondError(ApiError("INTERNAL", 500, "Error interno"))
        }
        status(HttpStatusCode.NotFound) { call, _ ->
            if (call.request.path().startsWith("/api/")) call.respondError(ApiError.notFound())
        }
    }
    // Solo la subida de portadas (admin, con sesión) admite más de 64 KiB.
    install(RequestBodyLimit) { bodyLimit { call -> if (call.request.path().endsWith("/cover")) ImageSniffer.MAX_BYTES.toLong() else app.limits.maxBodyBytes } }
    install(WebSockets) {
        pingPeriodMillis = app.limits.heartbeatMs
        timeoutMillis = app.limits.heartbeatMs * 2
        maxFrameSize = 64 * 1024
    }
    install(gate(app, ipResolver))

    val publicSockets = ConnectionLimiter(app.limits.maxWsPerIp, app.limits.maxWsTotal)
    val adminSockets = ConnectionLimiter(app.limits.maxWsPerIp, app.limits.maxWsTotal)

    routing {
        route("/api/v1") {
            get("/health") {
                val dbOk = runCatching { app.db.appState().get(); "ok" }.getOrElse { "error" }
                call.respond(if (dbOk == "ok") HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable, Health("ok", dbOk))
            }
            get("/state") { call.respond(app.state.snapshot(admin = false)) }
            // Datos públicos de la sesión en marcha (nunca reglas ni biblioteca).
            get("/sessions/current") { call.respond(app.sessions.publicState()) }
            votingRoutes(app)
            eventSocket("/ws", app, app.events.public, publicSockets)

            adminRoutes(app, adminSockets, publicSockets)
        }
        // SPA: archivo exacto si existe; cualquier otra ruta que no sea /api devuelve index.html.
        get("{path...}") {
            val path = call.parameters.getAll("path").orEmpty().joinToString("/")
            if (path.contains("..") || path.startsWith("api/")) return@get call.respond(HttpStatusCode.NotFound)
            val exact = path.takeIf { it.isNotEmpty() }?.let { assets.open(it) }
            val (stream, name) = if (exact != null) exact to path else (assets.open("index.html") to "index.html")
            if (stream == null) return@get call.respond(HttpStatusCode.NotFound)
            val bytes = stream.use { it.readBytes() }
            call.respondBytes(bytes, ContentType.defaultForFilePath(name))
        }
    }
}

private suspend fun ApplicationCall.respondError(e: ApiError) {
    e.retryAfterMs?.let { response.header(HttpHeaders.RetryAfter, ((it + 999) / 1000).toString()) }
    respond(HttpStatusCode.fromValue(e.status), ErrorEnvelope(ErrorBody(e.code, e.message ?: "", e.retryAfterMs, e.details)))
}
