package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.errors.ApiError
import app.jukebox.library.TrackQuery
import app.jukebox.queue.AddToQueue
import app.jukebox.queue.MoveRequest
import app.jukebox.settings.AppSettings
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondBytes
import io.ktor.server.response.header
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class VoteRequest(val trackId: Long)

/** Rutas públicas de votación y cola. El cliente se identifica por la IP de origen, nunca por un dato que envíe la web. */
fun Route.votingRoutes(app: Jukebox) {
    get("/session") { call.respond(app.voting.clientSession(call.attributes[ClientIpKey])) }
    get("/queue") { call.respond(app.queue.state()) }
    get("/playback") { call.respond(app.playback.snapshot(admin = false)) }
    get("/tags") { call.respond(app.voting.catalogTags()) }
    // Portada del álbum de la pista. Se revalida siempre (ETag): si el administrador la cambia, la web la ve en la siguiente petición.
    get("/cover/{trackId}") {
        val c = app.covers.forTrack(call.id("trackId")) ?: throw ApiError.notFound()
        val etag = "\"${c.etag}\""
        call.response.header(HttpHeaders.ETag, etag)
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        if (call.request.headers[HttpHeaders.IfNoneMatch] == etag) call.respond(HttpStatusCode.NotModified)
        else call.respondBytes(c.data, ContentType.parse(c.mime))
    }
    get("/sessions/current/tracks") {
        val p = call.request.queryParameters
        val query = TrackQuery(
            q = p["q"].orEmpty().take(200),
            tagIds = p.getAll("tag").orEmpty().map { it.toLongOrNull() ?: throw ApiError.validation("tag no válido") },
        )
        val page = p["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val pageSize = p["pageSize"]?.toIntOrNull()?.coerceIn(1, 50) ?: 25
        call.respond(app.voting.catalog(call.attributes[ClientIpKey], query, page, pageSize))
    }
    post("/votes") {
        val body = call.receive<VoteRequest>()
        val key = call.request.headers["Idempotency-Key"]
        call.respond(app.voting.cast(call.attributes[ClientIpKey], body.trackId, key))
    }
}

/** Cola, reproductor y configuración. Se montan dentro del grupo `/admin` protegido (ver [adminRoutes]). */
fun Route.queueAdminRoutes(app: Jukebox) {
    get("/queue") { call.respond(app.queue.adminView()) }
    post("/queue") {
        val b = call.receive<AddToQueue>()
        val entry = app.queue.addAdmin(b.trackId, b.mode, b.confirm)
        app.playback.sync()
        call.respond(HttpStatusCode.Created, buildJsonObject { put("entryId", entry.id) })
    }
    delete("/queue/{id}") { app.queue.removeAdmin(call.id()); call.respond(HttpStatusCode.NoContent) }
    post("/queue/{id}/move") { app.queue.move(call.id(), call.receive<MoveRequest>().direction); call.respond(HttpStatusCode.NoContent) }
    get("/playback") { call.respond(app.playback.snapshot(admin = true)) }
    post("/playback/skip") { app.playback.skip(); call.respond(HttpStatusCode.NoContent) }
    post("/playback/pause") { app.playback.pause(); call.respond(HttpStatusCode.NoContent) }
    post("/playback/resume") { app.playback.resume(); call.respond(HttpStatusCode.NoContent) }
    post("/playback/stop") { app.playback.stop(); call.respond(HttpStatusCode.NoContent) }
    get("/tracks/{id}/playability") { call.respond(app.queue.playability(call.id())) }

    get("/settings") { call.respond(app.settings.current) }
    put("/settings") { call.respond(app.settings.update(call.receive<AppSettings>()).also { app.covers.kick(); app.queue.republish() }) }
}
