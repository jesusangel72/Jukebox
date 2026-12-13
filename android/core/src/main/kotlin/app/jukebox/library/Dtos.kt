package app.jukebox.library

import app.jukebox.persistence.Track
import app.jukebox.persistence.TrackTagRow
import kotlinx.serialization.Serializable

@Serializable
data class Page<T>(val items: List<T>, val page: Int, val pageSize: Int, val total: Int)

@Serializable
data class TagRef(
    val id: Long,
    val name: String,
    val category: String,
    val color: String? = null,
    val icon: String? = null,
    val active: Boolean = true,
    val source: String? = null,
)

@Serializable
data class TagDto(
    val id: Long,
    val name: String,
    val category: String,
    val description: String? = null,
    val color: String? = null,
    val icon: String? = null,
    val active: Boolean,
    val trackCount: Int,
)

@Serializable
data class TrackDto(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val trackNumber: Int? = null,
    /** Año efectivo: el manual si existe, si no el del archivo. */
    val year: Int? = null,
    val releaseYearManual: Int? = null,
    val available: Boolean,
    val unavailableReason: String? = null,
    val missingSince: Long? = null,
    val blocked: Boolean,
    val blockReason: String? = null,
    val lastPlayedAt: Long? = null,
    val tags: List<TagRef> = emptyList(),
)

fun Track.toDto(tags: List<TrackTagRow>) = TrackDto(
    id = id, title = title, artist = artist, album = album, durationMs = durationMs, trackNumber = trackNumber,
    year = releaseYearManual ?: releaseYear, releaseYearManual = releaseYearManual,
    available = available, unavailableReason = unavailableReason, missingSince = missingSince,
    blocked = blocked, blockReason = blockReason, lastPlayedAt = lastPlayedAt,
    tags = tags.map { TagRef(it.tagId, it.name, it.category, it.color, it.icon, it.active, it.assignmentSource) },
)

@Serializable
data class RelinkCandidates(val track: TrackDto, val candidates: List<TrackDto>)

@Serializable
data class ScanProgress(
    val state: String = "IDLE", // IDLE | RUNNING | DONE | ABORTED | FAILED
    val total: Int = 0,
    val processed: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val moved: Int = 0,
    val missing: Int = 0,
    val duplicates: Int = 0,
    val errors: Int = 0,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    /** Motivo del aborto o fallo (SOURCE_UNAVAILABLE, EMPTY_SCAN, …). */
    val message: String? = null,
)
