package app.jukebox.settings

import app.jukebox.ApiJson
import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.SettingsRow
import app.jukebox.tags.TagCategory
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Parámetros de votación y cola (docs/voting-rules.md §7). Todos se validan en el servidor. */
@Serializable
data class AppSettings(
    val voteIntervalMs: Long = 600_000,
    val maxPendingTracks: Int = 20,
    /** OLDEST_FIRST | LEAST_RECENTLY_PLAYED */
    val tieBreak: String = "OLDEST_FIRST",
    val trackRepeatMinutes: Int = 60,
    val artistRepeatCount: Int = 3,
    val showScores: Boolean = true,
    val showAdminBadge: Boolean = true,
    val autofill: Boolean = true,
    val reserveLeadMs: Long = 15_000,
    val startTimeoutMs: Long = 10_000,
    val resumeDelayMs: Long = 3_000,
    val minCatalogSize: Int = 20,
    val publicFilterCategories: List<String> = listOf("GENRE", "DECADE", "MOOD"),
    /** ALWAYS | CLEAR_ON_RESTART: qué pasa con las entradas manuales pendientes al reiniciar. */
    val queuePersistence: String = "ALWAYS",
    /** Buscar en Internet (iTunes Search) la portada de los álbumes que no la traen en el archivo. Solo se envía «artista álbum». */
    val coverAutoFetch: Boolean = true,
) {
    fun validate() {
        fun bad(msg: String): Nothing = throw ApiError.validation(msg)
        if (voteIntervalMs !in 0..86_400_000L) bad("voteIntervalMs debe estar entre 0 y 24 h")
        if (maxPendingTracks !in 1..500) bad("maxPendingTracks debe estar entre 1 y 500")
        if (tieBreak != "OLDEST_FIRST" && tieBreak != "LEAST_RECENTLY_PLAYED") bad("tieBreak no válido")
        if (trackRepeatMinutes !in 0..10_080) bad("trackRepeatMinutes debe estar entre 0 y 10080")
        if (artistRepeatCount !in 0..50) bad("artistRepeatCount debe estar entre 0 y 50")
        if (reserveLeadMs !in 0..120_000L) bad("reserveLeadMs debe estar entre 0 y 120 s")
        if (startTimeoutMs !in 1_000..120_000L) bad("startTimeoutMs debe estar entre 1 y 120 s")
        if (resumeDelayMs !in 0..60_000L) bad("resumeDelayMs debe estar entre 0 y 60 s")
        if (minCatalogSize !in 0..10_000) bad("minCatalogSize debe estar entre 0 y 10000")
        if (publicFilterCategories.any { it !in TagCategory.ALL }) bad("publicFilterCategories contiene una categoría desconocida")
        if (queuePersistence != "ALWAYS" && queuePersistence != "CLEAR_ON_RESTART") bad("queuePersistence no válido")
    }
}

/** Configuración con caché en memoria (un solo proceso escribe). Se carga en [load] antes de aceptar peticiones. */
class SettingsService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
) {
    @Volatile
    var current: AppSettings = AppSettings()
        private set

    suspend fun load() {
        current = db.settings().get()?.let { runCatching { ApiJson.decodeFromString(AppSettings.serializer(), it.json) }.getOrNull() } ?: AppSettings()
    }

    suspend fun update(new: AppSettings): AppSettings {
        new.validate()
        writer.write {
            val old = current
            if (old == new) return@write
            db.settings().put(SettingsRow(json = ApiJson.encodeToString(AppSettings.serializer(), new)))
            audit.record("admin", "SETTINGS_UPDATED", details = diff(old, new))
            emit("settings.updated", buildJsonObject {
                put("showScores", new.showScores)
                put("voteIntervalMs", new.voteIntervalMs)
            })
        }
        // La caché solo cambia tras el commit: si la transacción falla, no queda un valor que no está en la base de datos.
        current = new
        return new
    }

    private fun diff(a: AppSettings, b: AppSettings): String {
        val ja = ApiJson.encodeToJsonElement(AppSettings.serializer(), a) as kotlinx.serialization.json.JsonObject
        val jb = ApiJson.encodeToJsonElement(AppSettings.serializer(), b) as kotlinx.serialization.json.JsonObject
        return jb.filter { (k, v) -> ja[k] != v }.entries.joinToString("; ") { (k, v) -> "$k: ${ja[k]} → $v" }
    }
}
