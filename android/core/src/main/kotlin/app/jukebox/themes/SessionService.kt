package app.jukebox.themes

import app.jukebox.ApiJson
import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.library.Page
import app.jukebox.library.toDto
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.MusicSession
import app.jukebox.persistence.SessionTrack
import app.jukebox.queue.QueueService
import app.jukebox.time.Clock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sesiones de música: una ejecución concreta de una temática (docs/themes.md §3–§5).
 * Todas las operaciones son una única transacción; los eventos salen solo tras el commit.
 *
 * Cambiar o terminar la sesión y recalcular su catálogo también ajustan votos y cola en la MISMA transacción
 * ([QueueService.transition], [QueueService.onTracksLeftCatalog]): si algo falla no queda nada a medias.
 */
class SessionService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val queue: QueueService,
    private val minCatalogSize: () -> Int,
) {
    suspend fun current(): SessionDto? = db.sessions().active()?.let { dto(it) }

    /** La sesión en marcha y, si la temática cambió desde entonces, el detalle de los cambios sin aplicar. */
    suspend fun currentWithPending(): CurrentSession {
        val s = db.sessions().active() ?: return CurrentSession(null)
        return CurrentSession(dto(s), pending(s))
    }

    suspend fun history(page: Int, pageSize: Int): Page<SessionDto> =
        Page(db.sessions().page(pageSize, page * pageSize).map { dto(it) }, page, pageSize, db.sessions().count())

    suspend fun activate(req: ActivateRequest): SessionDto {
        val id = writer.write {
            validate(req.transition)
            val loaded = db.loadTheme(req.themeId)
            if (loaded.theme.archived) throw ApiError.conflict("THEME_ARCHIVED", "La temática está archivada")
            val ev = db.evaluate(loaded.spec)
            if (ev.votable.isEmpty()) throw ApiError.conflict("THEME_CATALOG_EMPTY", "El catálogo está vacío: no se puede activar")
            if (ev.hash != req.previewHash) throw ApiError.conflict("PREVIEW_STALE", "El catálogo cambió desde la vista previa; revísalo de nuevo")

            val now = clock.nowMs()
            val previous = db.sessions().active()
            previous?.let { db.sessions().update(it.copy(status = "ENDED", endedAt = now, endReason = "REPLACED")) }
            val id = db.sessions().insert(
                MusicSession(
                    themeId = loaded.theme.id, status = "ACTIVE", startedAt = now,
                    themeNameSnapshot = loaded.theme.name, descriptionSnapshot = loaded.theme.description,
                    configSnapshot = snapshot(loaded, req.transition),
                ),
            )
            db.sessions().putTracks(ev.selected.map { (trackId, origin) -> SessionTrack(id, trackId, origin.name) })
            db.appState().setActiveSession(id)
            db.appState().playIfStopped()
            previous?.let { queue.transition(this, it, id, req.transition) }
            audit.record("admin", "SESSION_ACTIVATED", "session:$id", "${loaded.theme.name}; ${ev.votable.size} votables; ${req.transition}")

            emit("theme.updated", buildJsonObject {
                put("name", loaded.theme.name)
                loaded.theme.description?.let { put("description", it) }
            })
            emit("session.updated", sessionPayload(db.sessions().get(id)))
            emit("catalog.updated", catalogPayload(1, ev.votable.size, ev.votable.size, 0))
            emit("themes.updated", adminOnly = true)
            id
        }
        return dto(db.sessions().get(id)!!)
    }

    suspend fun end(transition: Transition) {
        writer.write {
            validate(transition)
            val s = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna sesión en marcha")
            db.sessions().update(s.copy(status = "ENDED", endedAt = clock.nowMs(), endReason = "MANUAL"))
            db.appState().setActiveSession(null)
            queue.transition(this, s, null, transition)
            audit.record("admin", "SESSION_ENDED", "session:${s.id}", transition.toString())
            emit("session.updated", sessionPayload(null))
            emit("themes.updated", adminOnly = true)
        }
    }

    /** Aplica a la sesión en marcha los cambios hechos en su temática. [previewHash] (opcional) evita aplicar algo que no se revisó. */
    suspend fun apply(previewHash: String?): SessionDto {
        val id = writer.write {
            val s = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna sesión en marcha")
            recompute(this, s, previewHash).id
        }
        return dto(db.sessions().get(id)!!)
    }

    /** Recalcula el catálogo si [themeId] es la temática de la sesión en marcha. Para llamar dentro de otra transacción. */
    internal suspend fun recomputeFor(scope: DomainWriter.Scope, themeId: Long) {
        val s = db.sessions().active()?.takeIf { it.themeId == themeId }
            ?: throw ApiError.conflict("THEME_NOT_ACTIVE", "Esa temática no es la de la sesión en marcha")
        recompute(scope, s, null)
    }

    /** Sección pública del estado (`GET /state`) y de los clientes: nunca incluye reglas ni la biblioteca. */
    suspend fun publicState(): JsonElement = sessionPayload(db.sessions().active())

    // --- internos ---

    private suspend fun recompute(scope: DomainWriter.Scope, s: MusicSession, expectedHash: String?): MusicSession {
        val loaded = db.loadTheme(s.themeId)
        val ev = db.evaluate(loaded.spec)
        if (ev.votable.isEmpty()) throw ApiError.conflict("THEME_CATALOG_EMPTY", "Con esos cambios el catálogo quedaría vacío")
        if (expectedHash != null && expectedHash != ev.hash) throw ApiError.conflict("PREVIEW_STALE", "El catálogo cambió desde la vista previa; revísalo de nuevo")

        val current = db.sessions().trackOrigins(s.id).associate { it.trackId to it.origin }
        val wanted = ev.selected.mapValues { it.value.name }
        val removed = current.keys - wanted.keys
        val upserts = wanted.filter { (id, origin) -> current[id] != origin }
        if (removed.isEmpty() && upserts.isEmpty()) return s

        removed.chunked(CHUNK).forEach { db.sessions().deleteTracks(s.id, it) }
        db.sessions().putTracks(upserts.map { (id, origin) -> SessionTrack(s.id, id, origin) })
        queue.onTracksLeftCatalog(scope, s.id, removed)
        val added = (wanted.keys - current.keys).size
        val updated = s.copy(catalogVersion = s.catalogVersion + 1, configSnapshot = snapshot(loaded, null))
        db.sessions().update(updated)
        audit.record("admin", "SESSION_CATALOG_APPLIED", "session:${s.id}", "+$added -${removed.size}; v${updated.catalogVersion}")
        scope.emit("catalog.updated", catalogPayload(updated.catalogVersion, ev.votable.size, added, removed.size))
        scope.emit("session.updated", sessionPayload(updated))
        scope.emit("themes.updated", adminOnly = true)
        return updated
    }

    private suspend fun pending(s: MusicSession): PendingChanges {
        val loaded = db.loadTheme(s.themeId)
        val ev = db.evaluate(loaded.spec)
        val current = db.sessions().trackOrigins(s.id).map { it.trackId }.toSet()
        val added = ev.selected.keys - current
        val removed = current - ev.selected.keys
        return PendingChanges(
            added = added.size, removed = removed.size,
            addedTracks = tracks(added.take(SAMPLE)), removedTracks = tracks(removed.take(SAMPLE)),
            previewHash = ev.hash, warnings = db.warnings(loaded, ev, minCatalogSize()),
        )
    }

    private suspend fun tracks(ids: List<Long>) = db.tracks().getAll(ids).let { rows ->
        val tags = db.tags().forTracks(ids).groupBy { it.trackId }
        rows.sortedWith(compareBy({ it.artist.lowercase() }, { it.title.lowercase() })).map { it.toDto(tags[it.id].orEmpty()) }
    }

    private suspend fun dto(s: MusicSession) = SessionDto(
        id = s.id, themeId = s.themeId, themeName = s.themeNameSnapshot, description = s.descriptionSnapshot, status = s.status,
        startedAt = s.startedAt, endedAt = s.endedAt, endReason = s.endReason, catalogVersion = s.catalogVersion,
        selected = db.sessions().selectedCount(s.id), votable = db.sessions().votableCount(s.id),
    )

    private fun snapshot(l: LoadedTheme, transition: Transition?) = ApiJson.encodeToString(
        SessionConfigSnapshot.serializer(),
        SessionConfigSnapshot(
            matchMode = l.theme.matchMode,
            rules = l.rules.map { RuleDto(it.mode, it.type, it.tagId, it.yearFrom, it.yearTo) },
            overrides = l.overrides.map { SnapshotOverride(it.trackId, it.action) },
            transition = transition,
        ),
    )

    private fun validate(t: Transition) {
        if (t.current != "FINISH_CURRENT" && t.current != "SKIP_NOW") throw ApiError.validation("transition.current debe ser FINISH_CURRENT o SKIP_NOW")
        if (t.adminEntries != "CLEAR" && t.adminEntries != "KEEP") throw ApiError.validation("transition.adminEntries debe ser CLEAR o KEEP")
    }

    private fun sessionPayload(s: MusicSession?): JsonElement = buildJsonObject {
        if (s == null) put("musicSession", JsonNull) else {
            put("musicSession", buildJsonObject {
                put("id", s.id)
                put("themeName", s.themeNameSnapshot)
                s.descriptionSnapshot?.let { put("description", it) }
                put("startedAt", s.startedAt)
            })
            put("catalogVersion", s.catalogVersion)
        }
    }

    private fun catalogPayload(version: Int, total: Int, added: Int, removed: Int): JsonElement = buildJsonObject {
        put("catalogVersion", version)
        put("total", total)
        put("added", added)
        put("removed", removed)
    }

    private companion object {
        const val CHUNK = 500
        const val SAMPLE = 100
    }
}
