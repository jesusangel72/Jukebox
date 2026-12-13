package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.themes.ActivateRequest
import app.jukebox.themes.ApplyRequest
import app.jukebox.themes.RuleDto
import app.jukebox.themes.ThemeRequest
import app.jukebox.themes.Transition
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

@Serializable
data class RulesRequest(val rules: List<RuleDto>)

@Serializable
data class OverrideRequest(val action: String)

@Serializable
data class DuplicateRequest(val name: String? = null)

/** Temáticas y sesiones. Se montan dentro del grupo `/admin` protegido (ver [adminRoutes]). */
fun Route.themeRoutes(app: Jukebox) {
    get("/themes") { call.respond(app.themes.list()) }
    post("/themes") { call.respond(HttpStatusCode.Created, app.themes.create(call.receive<ThemeRequest>())) }
    get("/themes/{id}") { call.respond(app.themes.get(call.id())) }
    put("/themes/{id}") { call.respond(app.themes.update(call.id(), call.receive<ThemeRequest>())) }
    post("/themes/{id}/duplicate") {
        val body = runCatching { call.receive<DuplicateRequest>() }.getOrDefault(DuplicateRequest())
        call.respond(HttpStatusCode.Created, app.themes.duplicate(call.id(), body.name))
    }
    post("/themes/{id}/archive") { call.respond(app.themes.setArchived(call.id(), true)) }
    post("/themes/{id}/unarchive") { call.respond(app.themes.setArchived(call.id(), false)) }
    put("/themes/{id}/rules") { call.respond(app.themes.setRules(call.id(), call.receive<RulesRequest>().rules)) }
    put("/themes/{id}/overrides/{trackId}") {
        val apply = call.request.queryParameters["apply"]?.toBooleanStrictOrNull() ?: false
        app.themes.setOverride(call.id(), call.id("trackId"), call.receive<OverrideRequest>().action, apply)
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/themes/{id}/overrides/{trackId}") {
        val apply = call.request.queryParameters["apply"]?.toBooleanStrictOrNull() ?: false
        app.themes.clearOverride(call.id(), call.id("trackId"), apply)
        call.respond(HttpStatusCode.NoContent)
    }
    get("/themes/{id}/preview") {
        val p = call.request.queryParameters
        call.respond(
            app.themes.preview(
                call.id(), p["view"] ?: "VOTABLE",
                p["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                p["pageSize"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50,
            ),
        )
    }

    get("/sessions/current") { call.respond(app.sessions.currentWithPending()) }
    post("/sessions/activate") { call.respond(app.sessions.activate(call.receive<ActivateRequest>())) }
    post("/sessions/current/apply") {
        val body = runCatching { call.receive<ApplyRequest>() }.getOrDefault(ApplyRequest())
        call.respond(app.sessions.apply(body.previewHash))
    }
    post("/sessions/end") {
        app.sessions.end(runCatching { call.receive<Transition>() }.getOrDefault(Transition()))
        call.respond(HttpStatusCode.NoContent)
    }
    get("/sessions") {
        val p = call.request.queryParameters
        call.respond(app.sessions.history(p["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0, p["pageSize"]?.toIntOrNull()?.coerceIn(1, 100) ?: 20))
    }
}
