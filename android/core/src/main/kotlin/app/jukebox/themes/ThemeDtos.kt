package app.jukebox.themes

import app.jukebox.library.Page
import app.jukebox.library.TrackDto
import kotlinx.serialization.Serializable

@Serializable
data class RuleDto(
    val mode: String,
    val type: String,
    val tagId: Long? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    /** Solo en las respuestas: la etiqueta de la regla ya no se puede usar (desactivada o fusionada). */
    val invalid: Boolean = false,
    val tagName: String? = null,
)

@Serializable
data class OverrideDto(val action: String, val createdAt: Long, val track: TrackDto)

@Serializable
data class ThemeRequest(
    val name: String,
    val description: String? = null,
    val matchMode: String = "ANY",
    /** Solo al crear: reglas iniciales. */
    val rules: List<RuleDto>? = null,
)

@Serializable
data class ThemeSummary(
    val id: Long,
    val name: String,
    val description: String? = null,
    val matchMode: String,
    val archived: Boolean,
    val ruleCount: Int,
    val overrideCount: Int,
    /** Es la temática de la sesión en marcha. */
    val active: Boolean,
    val updatedAt: Long,
    /** Canciones votables hoy con las reglas de la temática; null en las archivadas (no se calcula). */
    val votable: Int? = null,
)

@Serializable
data class ThemeDetail(
    val id: Long,
    val name: String,
    val description: String? = null,
    val matchMode: String,
    val archived: Boolean,
    val active: Boolean,
    val rules: List<RuleDto>,
    val overrides: List<OverrideDto>,
    val updatedAt: Long,
)

@Serializable
data class Warning(val code: String, val message: String, val blocking: Boolean = false)

@Serializable
data class Breakdown(val rule: Int, val include: Int)

@Serializable
data class PreviewItem(val track: TrackDto, val origin: String, val discard: String? = null)

@Serializable
data class PreviewDto(
    /** Pistas votables (selección ∩ reproducibles). */
    val total: Int,
    /** Pistas seleccionadas por la temática, incluidas las que ahora no se pueden reproducir. */
    val selected: Int,
    val breakdown: Breakdown,
    val discarded: Map<String, Int>,
    val warnings: List<Warning>,
    val previewHash: String,
    /** VOTABLE o el motivo de descarte cuyo listado se muestra. */
    val view: String,
    val items: Page<PreviewItem>,
)

@Serializable
data class Transition(
    /** FINISH_CURRENT | SKIP_NOW: qué hacer con la canción que suena. */
    val current: String = "FINISH_CURRENT",
    /** CLEAR | KEEP: entradas manuales pendientes del administrador. */
    val adminEntries: String = "CLEAR",
)

@Serializable
data class ActivateRequest(val themeId: Long, val previewHash: String, val transition: Transition = Transition())

@Serializable
data class ApplyRequest(val previewHash: String? = null)

@Serializable
data class SessionDto(
    val id: Long,
    val themeId: Long,
    val themeName: String,
    val description: String? = null,
    val status: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    val endReason: String? = null,
    val catalogVersion: Int,
    val selected: Int,
    val votable: Int,
)

@Serializable
data class PendingChanges(
    val added: Int,
    val removed: Int,
    val addedTracks: List<TrackDto>,
    val removedTracks: List<TrackDto>,
    val previewHash: String,
    val warnings: List<Warning>,
)

@Serializable
data class CurrentSession(val session: SessionDto?, val pending: PendingChanges? = null)

/** Configuración congelada al activar/aplicar, para que el historial siga siendo explicable. */
@Serializable
data class SessionConfigSnapshot(
    val matchMode: String,
    val rules: List<RuleDto>,
    val overrides: List<SnapshotOverride>,
    val transition: Transition? = null,
)

@Serializable
data class SnapshotOverride(val trackId: Long, val action: String)
