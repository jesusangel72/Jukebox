package app.jukebox.errors

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Error de negocio con código estable (docs/api.md §1). El dominio lo lanza; la capa HTTP lo traduce.
 * `status` es el código HTTP, sin depender de Ktor.
 */
class ApiError(
    val code: String,
    val status: Int,
    message: String,
    val retryAfterMs: Long? = null,
    val details: JsonObject? = null,
) : RuntimeException(message) {
    companion object {
        fun badRequest(message: String = "Solicitud no válida") = ApiError("BAD_REQUEST", 400, message)
        fun validation(message: String, details: JsonObject? = null) = ApiError("VALIDATION_ERROR", 400, message, details = details)
        fun unauthenticated() = ApiError("UNAUTHENTICATED", 401, "Se requiere iniciar sesión")
        fun forbidden(code: String = "FORBIDDEN", message: String = "Acceso denegado") = ApiError(code, 403, message)
        fun notFound() = ApiError("NOT_FOUND", 404, "No encontrado")
        fun conflict(code: String, message: String) = ApiError(code, 409, message)
        fun rateLimited(retryAfterMs: Long) =
            ApiError("RATE_LIMITED", 429, "Demasiadas solicitudes", retryAfterMs = retryAfterMs)
    }
}

@Serializable
data class ErrorBody(
    val code: String,
    val message: String,
    val retryAfterMs: Long? = null,
    val details: JsonObject? = null,
)

@Serializable
data class ErrorEnvelope(val error: ErrorBody)
