package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.errors.ApiError
import app.jukebox.library.BatchTagRequest
import app.jukebox.library.DeleteFilesRequest
import app.jukebox.library.PatchTrack
import app.jukebox.library.TagDto
import app.jukebox.library.TrackQuery
import app.jukebox.tags.TagCategory
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class TagRequest(
    val name: String,
    val category: String? = null,
    val description: String? = null,
    val color: String? = null,
    val icon: String? = null,
)

@Serializable
data class MergeRequest(val intoTagId: Long)

@Serializable
data class RelinkRequest(val toTrackId: Long)

@Serializable
data class ScanRequest(val allowEmpty: Boolean = false)

internal fun ApplicationCall.id(name: String = "id"): Long =
    parameters[name]?.toLongOrNull() ?: throw ApiError.notFound()

/** Rutas de biblioteca y etiquetas. Se montan dentro del grupo `/admin` protegido (ver [adminRoutes]). */
fun Route.libraryRoutes(app: Jukebox) {
    // --- pistas ---
    get("/tracks") {
        val p = call.request.queryParameters
        val query = TrackQuery(
            q = p["q"].orEmpty().take(200),
            tagIds = p.getAll("tag").orEmpty().map { it.toLongOrNull() ?: throw ApiError.validation("tag no válido") },
            available = p["available"]?.toBooleanStrictOrNull(),
            blocked = p["blocked"]?.toBooleanStrictOrNull(),
        )
        val page = p["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val pageSize = p["pageSize"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
        call.respond(app.tracks.search(query, page, pageSize))
    }
    get("/tracks/{id}") { call.respond(app.tracks.get(call.id())) }
    post("/tracks/{id}/metadata") { call.respond(app.tracks.lookupMetadata(call.id())) }
    patch("/tracks/{id}") { call.respond(app.tracks.patch(call.id(), call.receive<PatchTrack>())) }
    post("/tracks/batch/tags") {
        val n = app.tracks.batchTags(call.receive<BatchTagRequest>())
        call.respond(buildJsonObject { put("affected", n) })
    }
    // Búsqueda de metadatos en lote: en segundo plano, una pista cada segundo (límite de MusicBrainz).
    post("/tracks/batch/metadata") {
        val ids = app.tracks.startMetadataBatch(call.receive<BatchTagRequest>())
        app.scope.launch { app.tracks.runMetadataBatch(ids) }
        call.respond(HttpStatusCode.Accepted, app.tracks.metadataBatch.value)
    }
    get("/tracks/batch/metadata") { call.respond(app.tracks.metadataBatch.value) }
    post("/tracks/batch/delete-files") { call.respond(app.tracks.deleteFiles(call.receive<DeleteFilesRequest>())) }
    post("/tracks/batch/delete-from-database") { call.respond(app.tracks.deleteFromDatabase(call.receive<DeleteFilesRequest>())) }
    post("/tracks/{id}/relink") {
        app.tracks.relink(call.id(), call.receive<RelinkRequest>().toTrackId)
        call.respond(HttpStatusCode.NoContent)
    }

    // --- biblioteca ---
    get("/library") {
        call.respond(buildJsonObject {
            put("source", app.librarySource?.label ?: "")
            put("tracks", app.db.tracks().count())
            put("available", app.db.tracks().countAvailable())
            put("unavailable", app.db.tracks().countUnavailable())
        })
    }
    get("/library/scan") { call.respond(app.indexer.progress.value) }
    post("/library/scan") {
        val body = runCatching { call.receive<ScanRequest>() }.getOrDefault(ScanRequest())
        val source = app.librarySource ?: throw ApiError.conflict("NO_LIBRARY_SOURCE", "No hay carpeta de música configurada en el anfitrión")
        if (!app.indexer.tryAcquire()) throw ApiError.conflict("SCAN_IN_PROGRESS", "Ya hay un escaneo en curso")
        app.scope.launch { app.indexer.scan(source, body.allowEmpty); app.covers.kick() }
        call.respond(HttpStatusCode.Accepted, app.indexer.progress.value)
    }
    // --- portadas de álbum (la subida llega como bytes de imagen, hasta 2 MiB: ver el límite de cuerpo en JukeboxServer) ---
    get("/covers") { call.respond(app.covers.status()) }
    get("/covers/missing") { call.respond(app.covers.missing()) }
    post("/covers/refresh") { app.covers.refreshMissing(); call.respond(HttpStatusCode.Accepted, app.covers.status()) }
    post("/covers/fetch") { app.covers.kick(); call.respond(HttpStatusCode.Accepted, app.covers.status()) }
    // `?trackOnly=1` limita la portada a esa pista; sin él, vale para todo su álbum (ver CoverService).
    put("/tracks/{id}/cover") { app.covers.assign(call.id(), call.receive<ByteArray>(), trackOnly = call.request.queryParameters["trackOnly"] == "1"); call.respond(HttpStatusCode.NoContent) }
    delete("/tracks/{id}/cover") { app.covers.remove(call.id(), trackOnly = call.request.queryParameters["trackOnly"] == "1"); call.respond(HttpStatusCode.NoContent) }
    post("/tracks/{id}/cover/fetch") { call.respond(buildJsonObject { put("found", app.covers.fetchNow(call.id(), trackOnly = call.request.queryParameters["trackOnly"] == "1")) }) }
    get("/library/missing") { call.respond(app.tracks.missingWithCandidates()) }

    // --- etiquetas ---
    get("/tags") { call.respond(app.tags.list()) }
    post("/tags") {
        val b = call.receive<TagRequest>()
        val t = app.tags.create(b.name, b.category ?: throw ApiError.validation("category es obligatoria"), b.description, b.color, b.icon)
        call.respond(HttpStatusCode.Created, TagDto(t.id, t.name, t.category, t.description, t.color, t.icon, t.active, 0))
    }
    put("/tags/{id}") {
        val b = call.receive<TagRequest>()
        val t = app.tags.update(call.id(), b.name, b.description, b.color, b.icon)
        call.respond(TagDto(t.id, t.name, t.category, t.description, t.color, t.icon, t.active, 0))
    }
    post("/tags/{id}/deactivate") { app.tags.setActive(call.id(), false); call.respond(HttpStatusCode.NoContent) }
    post("/tags/{id}/activate") { app.tags.setActive(call.id(), true); call.respond(HttpStatusCode.NoContent) }
    post("/tags/{id}/merge") {
        val moved = app.tags.merge(call.id(), call.receive<MergeRequest>().intoTagId)
        call.respond(buildJsonObject { put("moved", moved) })
    }
    get("/tag-categories") { call.respond(TagCategory.ALL) }
}
