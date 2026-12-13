package app.jukebox.persistence

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** Fila única (id = 1). Ver docs/architecture.md §6. */
@Entity(tableName = "app_state")
data class AppState(
    @PrimaryKey val id: Int = 1,
    val activeMusicSessionId: Long? = null,
    val playerDesiredState: String = "STOPPED",
    val epoch: Long = 0,
)

/** Votante identificado por su IPv4 de origen (docs/voting-rules.md §1). */
@Entity(tableName = "client")
data class Client(
    @PrimaryKey val ip: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val lastVoteAt: Long? = null,
)

/** Fila única (id = 1). Hash y sal en Base64 para que la clase de datos sea comparable. */
@Entity(tableName = "admin_credential")
data class AdminCredential(
    @PrimaryKey val id: Int = 1,
    val passwordHash: String,
    val salt: String,
    val iterations: Int,
)

/** El token nunca se guarda: solo su SHA-256 (hex). */
@Entity(tableName = "admin_session")
data class AdminSession(
    @PrimaryKey val tokenHash: String,
    val createdAt: Long,
    val expiresAt: Long,
    val lastUsedAt: Long,
)

@Entity(tableName = "audit_log")
data class AuditEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val actor: String,
    val action: String,
    val target: String? = null,
    val details: String? = null,
)

/** Pista de la biblioteca. Identidad estable = (source, sourceTrackId); `uri` puede cambiar si el archivo se mueve. */
@Entity(
    tableName = "track",
    indices = [Index(value = ["source", "sourceTrackId"], unique = true), Index("uri"), Index("available")],
)
data class Track(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val source: String,
    /** LOCAL: huella del contenido (SHA-256 de tamaño + 64 KiB centrales). */
    val sourceTrackId: String,
    val uri: String?,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val trackNumber: Int? = null,
    val releaseYear: Int? = null,
    /** Corrección manual del administrador; gana sobre [releaseYear] y la reindexación nunca la toca. */
    val releaseYearManual: Int? = null,
    /** título + artista + álbum en minúsculas y sin acentos, para búsquedas. */
    val searchText: String,
    val sizeBytes: Long = 0,
    val fileMtime: Long = 0,
    val available: Boolean = true,
    val unavailableReason: String? = null,
    val missingSince: Long? = null,
    val blocked: Boolean = false,
    val blockReason: String? = null,
    val playFailCount: Int = 0,
    val lastIndexedAt: Long = 0,
    val lastPlayedAt: Long? = null,
    val createdAt: Long = 0,
)

@Entity(tableName = "tag", indices = [Index(value = ["category", "normalizedName"], unique = true)])
data class Tag(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val normalizedName: String,
    val category: String,
    val description: String? = null,
    val color: String? = null,
    val icon: String? = null,
    val active: Boolean = true,
    /** Si la etiqueta se fusionó en otra: las reglas de temáticas deben apuntar a esta. */
    val mergedIntoId: Long? = null,
    val createdAt: Long = 0,
)

@Entity(
    tableName = "track_tag",
    primaryKeys = ["trackId", "tagId"],
    foreignKeys = [
        ForeignKey(Track::class, ["id"], ["trackId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Tag::class, ["id"], ["tagId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("tagId")],
)
data class TrackTag(
    val trackId: Long,
    val tagId: Long,
    val assignedAt: Long,
    /** MANUAL | INFERRED | IMPORT. La reindexación nunca sobrescribe MANUAL. */
    val assignmentSource: String,
)

/** Configuración reutilizable (docs/themes.md). `archived` sustituye al borrado: una temática con sesiones no se puede borrar. */
@Entity(tableName = "theme", indices = [Index(value = ["normalizedName"], unique = true)])
data class Theme(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val normalizedName: String,
    val description: String? = null,
    /** ALL | ANY: cómo se combinan las reglas INCLUDE. */
    val matchMode: String = "ANY",
    val archived: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

/** Regla automática. `mode` INCLUDE|EXCLUDE; `type` TAG (tagId) | YEAR_RANGE (yearFrom/yearTo) | ALL_LIBRARY. */
@Entity(
    tableName = "theme_rule",
    foreignKeys = [ForeignKey(Theme::class, ["id"], ["themeId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("themeId"), Index("tagId")],
)
data class ThemeRule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val themeId: Long,
    val mode: String,
    val type: String,
    val tagId: Long? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val position: Int = 0,
)

/** Excepción manual. La clave (themeId, trackId) impide contradicciones: cambiar de acción es un upsert. */
@Entity(
    tableName = "theme_track_override",
    primaryKeys = ["themeId", "trackId"],
    foreignKeys = [
        ForeignKey(Theme::class, ["id"], ["themeId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Track::class, ["id"], ["trackId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("trackId")],
)
data class ThemeTrackOverride(
    val themeId: Long,
    val trackId: Long,
    /** INCLUDE | EXCLUDE */
    val action: String,
    val createdAt: Long,
    val createdBy: String,
)

/** Ejecución concreta de una temática. `configSnapshot` conserva reglas y overrides del momento de activar/aplicar. */
@Entity(
    tableName = "music_session",
    foreignKeys = [ForeignKey(Theme::class, ["id"], ["themeId"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index("themeId"), Index("status")],
)
data class MusicSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val themeId: Long,
    /** ACTIVE | ENDED */
    val status: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    /** REPLACED | MANUAL */
    val endReason: String? = null,
    val themeNameSnapshot: String,
    val descriptionSnapshot: String? = null,
    val configSnapshot: String,
    val catalogVersion: Int = 1,
)

/**
 * Catálogo de la sesión materializado: la *selección* de la temática, antes del filtro técnico.
 * Lo votable en cada momento es esta tabla ∩ `available AND NOT blocked` (se calcula, no se guarda).
 */
@Entity(
    tableName = "session_track",
    primaryKeys = ["musicSessionId", "trackId"],
    foreignKeys = [
        ForeignKey(MusicSession::class, ["id"], ["musicSessionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Track::class, ["id"], ["trackId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("trackId")],
)
data class SessionTrack(
    val musicSessionId: Long,
    val trackId: Long,
    /** RULE | INCLUDE (inclusión manual) */
    val origin: String,
)

/** Historial de votos: solo se cierra (status/closedAt/closedReason), nunca se borra. */
@Entity(
    tableName = "vote",
    foreignKeys = [
        ForeignKey(MusicSession::class, ["id"], ["musicSessionId"]),
        ForeignKey(Track::class, ["id"], ["trackId"]),
    ],
    indices = [Index(value = ["clientIp", "idempotencyKey"], unique = true), Index("musicSessionId"), Index("trackId")],
)
data class Vote(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val musicSessionId: Long,
    val clientIp: String,
    val trackId: Long,
    val castAt: Long,
    val idempotencyKey: String? = null,
    /** ACTIVE | CONSUMED | VOIDED (SUPERSEDED solo existe en el historial anterior a que los votos se acumulasen) */
    val status: String = "ACTIVE",
    val closedAt: Long? = null,
    val closedReason: String? = null,
)

/** Voto vigente. Un cliente puede tener varios a la vez (cada voto tras vencer el intervalo se acumula): la clave es el propio voto. */
@Entity(
    tableName = "active_vote",
    primaryKeys = ["voteId"],
    foreignKeys = [
        ForeignKey(MusicSession::class, ["id"], ["musicSessionId"]),
        ForeignKey(Vote::class, ["id"], ["voteId"]),
        ForeignKey(Track::class, ["id"], ["trackId"]),
    ],
    indices = [Index(value = ["musicSessionId", "trackId"]), Index(value = ["musicSessionId", "clientIp"]), Index("trackId")],
)
data class ActiveVote(
    val musicSessionId: Long,
    val clientIp: String,
    val voteId: Long,
    val trackId: Long,
    val castAt: Long,
)

/** Cola e historial de reproducción. Solo las entradas ADMIN existen como PENDING; las demás nacen RESERVED. */
@Entity(
    tableName = "queue_entry",
    foreignKeys = [
        ForeignKey(MusicSession::class, ["id"], ["musicSessionId"]),
        ForeignKey(Track::class, ["id"], ["trackId"]),
    ],
    indices = [Index("status"), Index(value = ["musicSessionId", "status"]), Index("trackId")],
)
data class QueueEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val musicSessionId: Long,
    val trackId: Long,
    /** VOTED | ADMIN | AUTOFILL */
    val kind: String,
    /** PRIORITY | END (solo ADMIN) */
    val lane: String? = null,
    val position: Int = 0,
    /** PENDING | RESERVED | PLAYING | PLAYED | SKIPPED | FAILED */
    val status: String,
    val createdAt: Long,
    val createdBy: String,
    val reservedAt: Long? = null,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val endReason: String? = null,
    val voteCountAtStart: Int? = null,
    val error: String? = null,
)

/** Fila única (id = 1) con la configuración como JSON tipado y validado en el servidor. */
@Entity(tableName = "settings")
data class SettingsRow(
    @PrimaryKey val id: Int = 1,
    val json: String,
)

/**
 * Portada de un álbum, compartida por todas sus pistas. `albumKey` = artista|álbum normalizados ([app.jukebox.covers.CoverKey]).
 * `source`: MANUAL (subida por el administrador) > EMBEDDED (dentro del archivo de audio) > ONLINE (descargada) > NONE (se buscó y
 * no hay; `data` vacío, evita repetir la búsqueda cada vez). `etag` sirve para la caché del navegador.
 */
@Entity(tableName = "album_cover")
data class AlbumCover(
    @PrimaryKey val albumKey: String,
    val source: String,
    val mime: String,
    val data: ByteArray,
    val etag: String,
    val updatedAt: Long,
)

