package app.jukebox.server

import app.jukebox.Jukebox
import app.jukebox.errors.ApiError
import androidx.room.useWriterConnection
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val ADMIN_COOKIE = "admin_session"

@Serializable
data class SetupRequest(val code: String, val password: String)

@Serializable
data class LoginRequest(val password: String)

@Serializable
data class ChangePasswordRequest(val current: String, val password: String)

/** Rechaza con 401 toda petición sin cookie de sesión de administrador vigente. */
private fun adminGuard(app: Jukebox) = createRouteScopedPlugin("AdminGuard") {
    onCall { call ->
        val token = call.request.cookies[ADMIN_COOKIE]
        if (token == null || !app.adminAuth.validate(token)) throw ApiError.unauthenticated()
    }
}

/**
 * Rutas de administración. REGLA: todo lo que cuelga de `/admin` está tras [adminGuard], sin excepciones.
 * El alta y el login viven en `/auth/setup` y `/auth/login` a propósito: Ktor reutiliza el nodo `admin` del árbol de rutas, así que un
 * `post("/admin/login")` hermano heredaría el guard (y sería inalcanzable). `ServerSecurityTest` recorre el router
 * y falla si alguna ruta de `/admin` responde sin credenciales.
 */
fun Route.adminRoutes(app: Jukebox, sockets: ConnectionLimiter, publicSockets: ConnectionLimiter) {
    post("/auth/setup") {
        val body = call.receive<SetupRequest>()
        app.adminAuth.setup(call.attributes[ClientIpKey], body.code, body.password)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/auth/login") {
        val body = call.receive<LoginRequest>()
        val login = app.adminAuth.login(call.attributes[ClientIpKey], body.password)
        call.response.cookies.append(
            Cookie(
                name = ADMIN_COOKIE,
                value = login.token,
                maxAge = (login.expiresAt - app.clock.nowMs()).div(1000).toInt(),
                path = "/",
                httpOnly = true,
                // Sin `secure`: la LAN usa HTTP (docs/security.md §3).
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        call.respond(buildJsonObject { put("expiresAt", login.expiresAt) })
    }

    route("/admin") {
        install(adminGuard(app))

        post("/logout") {
            app.adminAuth.logout(call.request.cookies[ADMIN_COOKIE]!!)
            call.response.cookies.append(Cookie(ADMIN_COOKIE, "", maxAge = 0, path = "/", httpOnly = true, extensions = mapOf("SameSite" to "Strict")))
            call.respond(HttpStatusCode.NoContent)
        }

        post("/password") {
            val body = call.receive<ChangePasswordRequest>()
            app.adminAuth.changePassword(call.attributes[ClientIpKey], call.request.cookies[ADMIN_COOKIE]!!, body.current, body.password)
            call.respond(HttpStatusCode.NoContent)
        }

        // Copia consistente de toda la base de datos (incluye el hash de la contraseña y las portadas): solo la ve quien ya es administrador.
        get("/backup") {
            val file = File.createTempFile("jukebox-backup", ".db").also { it.delete() }
            try {
                app.db.useWriterConnection { it.usePrepared("VACUUM INTO '${file.path.replace("'", "''")}'") { stmt -> stmt.step() } }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm").format(Date(app.clock.nowMs()))
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"jukebox-$stamp.db\"")
                call.respondBytes(file.readBytes(), ContentType.Application.OctetStream)
            } finally {
                file.delete()
            }
        }

        get("/me") {
            call.respond(buildJsonObject {
                put("authenticated", true)
                app.adminAuth.expiresAt(call.request.cookies[ADMIN_COOKIE]!!)?.let { put("expiresAt", it) }
            })
        }

        get("/status") {
            val dbOk = runCatching { app.db.appState().get(); "ok" }.getOrElse { "error" }
            call.respond(buildJsonObject {
                put("uptimeMs", app.clock.nowMs() - app.startedAt)
                put("epoch", app.events.epoch)
                put("db", dbOk)
                put("connections", buildJsonObject {
                    put("public", app.events.public.subscriberCount)
                    put("admin", app.events.admin.subscriberCount)
                    put("publicIps", publicSockets.distinctIps())
                })
            })
        }

        get("/state") { call.respond(app.state.snapshot(admin = true)) }

        get("/audit") {
            val page = call.request.queryParameters["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val pageSize = call.request.queryParameters["pageSize"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
            val (items, total) = app.audit.page(page, pageSize)
            call.respond(buildJsonObject {
                put("page", page)
                put("pageSize", pageSize)
                put("total", total)
                put("items", buildJsonArray {
                    items.forEach {
                        add(buildJsonObject {
                            put("id", it.id)
                            put("at", it.at)
                            put("actor", it.actor)
                            put("action", it.action)
                            it.target?.let { t -> put("target", t) }
                            it.details?.let { d -> put("details", d) }
                        })
                    }
                })
            })
        }

        libraryRoutes(app)
        themeRoutes(app)
        queueAdminRoutes(app)

        eventSocket("/ws", app, app.events.admin, sockets)
    }
}
