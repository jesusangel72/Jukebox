package app.jukebox.queue

import app.jukebox.ApiJson
import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.library.Text
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.MusicSession
import app.jukebox.persistence.QueueEntry
import app.jukebox.persistence.Track
import app.jukebox.settings.SettingsService
import app.jukebox.themes.Transition
import app.jukebox.time.Clock
import app.jukebox.voting.Candidate
import app.jukebox.voting.QueueOrdering
import app.jukebox.voting.VoteContext
import app.jukebox.voting.VoteLedger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Cola de reproducción (docs/voting-rules.md §5). Orden de los pendientes: ADMIN/PRIORITY → votadas (ranking) → ADMIN/END
 * → autorrelleno. La siguiente se *reserva* (RESERVED) poco antes de que acabe la actual y ya no cambia.
 *
 * Esta clase es la API que usará el controlador de reproducción (Fase 6): `reserveNext`, `start`, `finish`, `fail`.
 * Cada operación es una transacción; los eventos salen tras el commit.
 */
class QueueService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val settings: SettingsService,
    private val ledger: VoteLedger,
) {
    // ---------------------------------------------------------------- consulta

    /** Estado de la cola. `admin=true` añade ids de entrada, carril y marcas de fuera de catálogo. */
    suspend fun state(admin: Boolean = false): QueueState {
        val s = settings.current
        val now = clock.nowMs()
        val session = db.sessions().active()
        val playing = db.queue().playing()
        val reserved = db.queue().reserved()

        val adminPending = session?.let { db.queue().pendingAdmin(it.id) }.orEmpty()
        val scores = session?.let { db.votes().scores(it.id) }.orEmpty()
            .filter { it.trackId != playing?.trackId && it.trackId != reserved?.trackId }
        val votedTracks = db.tracks().getAll(scores.map { it.trackId }).filter { it.available && !it.blocked }.associateBy { it.id }
        val members = session?.let { db.sessions().members(it.id, votedTracks.keys.toList()) }.orEmpty().toSet()
        val ctx = session?.let { VoteContext.build(db, s, now, it.id, null) }
        val ranked = QueueOrdering.rank(
            scores.filter { it.trackId in members }.map { Candidate(it.trackId, it.score, it.oldest, votedTracks.getValue(it.trackId).lastPlayedAt) },
            s.tieBreak,
        )
        val (ready, delayed) = ranked.partition { ctx?.repeatBlocker(votedTracks.getValue(it.trackId)) == null }

        val needed = listOfNotNull(playing?.trackId, reserved?.trackId) + adminPending.map { it.trackId } + ranked.map { it.trackId }
        val byId = db.tracks().getAll(needed.distinct()).associateBy { it.id }
        val outside = if (admin && session != null) {
            val inside = db.sessions().members(session.id, adminPending.map { it.trackId }).toSet()
            adminPending.map { it.trackId }.filter { it !in inside }.toSet()
        } else emptySet()

        fun kindOf(e: QueueEntry) = if (e.kind == "ADMIN" && !s.showAdminBadge && !admin) "VOTED" else e.kind
        fun entryItem(e: QueueEntry, position: Int? = null) = QueueItem(
            track = byId.getValue(e.trackId).toQueueTrack(), kind = kindOf(e),
            score = if (s.showScores && e.kind == "VOTED") e.voteCountAtStart else null,
            position = position, startedAt = e.startedAt,
            entryId = if (admin) e.id else null, lane = if (admin) e.lane else null, status = if (admin) e.status else null,
            outsideCatalog = if (admin && e.trackId in outside) true else null,
        )
        // Si la reservada aún no empezó, su puntuación es la de los votos vigentes en este momento.
        suspend fun reservedItem(e: QueueEntry) = entryItem(e).let {
            if (s.showScores && e.kind == "VOTED" && session != null) it.copy(score = db.votes().scoreOf(e.musicSessionId, e.trackId)) else it
        }

        var n = 0
        val pending = buildList {
            adminPending.filter { it.lane == "PRIORITY" }.forEach { add(entryItem(it, ++n)) }
            (ready + delayed).forEach { c ->
                add(
                    QueueItem(
                        track = byId.getValue(c.trackId).toQueueTrack(), kind = "VOTED",
                        score = if (s.showScores) c.score else null, position = ++n,
                        delayed = if (c in delayed) true else null,
                    ),
                )
            }
            adminPending.filter { it.lane != "PRIORITY" }.forEach { add(entryItem(it, ++n)) }
        }
        // Vista previa del autorrelleno: si hay menos de AUTOFILL_AHEAD pendientes se muestran las que sonarían a continuación.
        // No son entradas guardadas: los votos que lleguen pasan por delante y la elección real usa la misma función (autofillPlan).
        val ahead = if (s.autofill && session != null) (AUTOFILL_AHEAD - pending.size - (if (reserved != null) 1 else 0)).coerceAtLeast(0) else 0
        val preview = if (ahead == 0) emptyList() else {
            val exclude = listOfNotNull(playing?.trackId, reserved?.trackId).toSet() + pending.map { it.track.id }
            autofillPlan(session!!, now, ahead, exclude).map { QueueItem(track = it.toQueueTrack(), kind = "AUTOFILL", position = ++n) }
        }
        val all = pending + preview
        return QueueState(
            current = playing?.let { entryItem(it) },
            next = reserved?.let { reservedItem(it) },
            pending = all.take(MAX_PUBLIC), pendingTotal = all.size, serverTime = now,
        )
    }

    suspend fun adminView(historySize: Int = 20): AdminQueue {
        val history = db.queue().history(historySize)
        val tracks = db.tracks().getAll(history.map { it.trackId }.distinct()).associateBy { it.id }
        return AdminQueue(
            state(admin = true),
            history.map {
                PlayedItem(it.id, tracks.getValue(it.trackId).toQueueTrack(), it.kind, it.status, it.endReason, it.startedAt, it.endedAt, it.voteCountAtStart)
            },
        )
    }

    /** Puntuaciones de todas las pistas con votos vigentes (o `hidden` si el administrador no quiere mostrarlas). */
    suspend fun votesPayload(): JsonElement {
        val session = db.sessions().active()
        if (!settings.current.showScores) return buildJsonObject { put("hidden", true) }
        val scores = session?.let { db.votes().scores(it.id) }.orEmpty()
        return buildJsonObject {
            put("scores", JsonObject(scores.associate { it.trackId.toString() to kotlinx.serialization.json.JsonPrimitive(it.score) }))
        }
    }

    suspend fun playability(trackId: Long): Playability {
        val t = db.tracks().get(trackId) ?: throw ApiError.notFound()
        val reasons = buildList {
            if (!t.available) add(PlayabilityReason(t.unavailableReason ?: "UNAVAILABLE", when (t.unavailableReason) {
                "FILE_MISSING" -> "El archivo ya no está en la carpeta de música"
                "PLAY_ERROR" -> "Falló al reproducirse varias veces seguidas"
                else -> "No disponible"
            }))
            if (t.blocked) add(PlayabilityReason("BLOCKED", "Bloqueada por el administrador" + (t.blockReason?.let { ": $it" } ?: "")))
            db.sessions().active()?.let { if (db.sessions().members(it.id, listOf(trackId)).isEmpty()) add(PlayabilityReason("NOT_IN_CATALOG", "No pertenece al catálogo votable de la sesión")) }
        }
        return Playability(t.available && !t.blocked, reasons)
    }

    // ---------------------------------------------------------------- reserva y reproducción

    suspend fun reserveNext(): QueueEntry? = writer.write { reserveNextIn(this) }

    /** Reserva la siguiente solo si no suena ni hay reservada nada (la primera votación en una cola vacía). */
    internal suspend fun reserveIfIdle(scope: DomainWriter.Scope) {
        if (db.queue().playing() == null && db.queue().reserved() == null) reserveNextIn(scope)
    }

    internal suspend fun reserveNextIn(scope: DomainWriter.Scope): QueueEntry? {
        val session = db.sessions().active() ?: return null
        db.queue().reserved()?.let { return it }
        val s = settings.current
        val now = clock.nowMs()
        val admin = db.queue().pendingAdmin(session.id)

        suspend fun reserveAdmin(list: List<QueueEntry>): QueueEntry? {
            for (e in list) {
                val t = db.tracks().get(e.trackId)
                if (t == null || !t.available || t.blocked) {
                    db.queue().update(e.copy(status = "SKIPPED", endedAt = now, endReason = "TRACK_UNAVAILABLE"))
                    continue
                }
                return e.copy(status = "RESERVED", reservedAt = now).also { db.queue().update(it) }
            }
            return null
        }

        val entry = reserveAdmin(admin.filter { it.lane == "PRIORITY" })
            ?: reserveVoted(session, now)
            ?: reserveAdmin(admin.filter { it.lane != "PRIORITY" })
            ?: if (s.autofill) reserveAutofill(session, now) else null
        scope.queueChanged(entry != null)
        return entry
    }

    private suspend fun reserveVoted(session: MusicSession, now: Long): QueueEntry? {
        val scores = db.votes().scores(session.id)
        if (scores.isEmpty()) return null
        val tracks = db.tracks().getAll(scores.map { it.trackId }).filter { it.available && !it.blocked }.associateBy { it.id }
        val members = db.sessions().members(session.id, tracks.keys.toList()).toSet()
        val ctx = VoteContext.build(db, settings.current, now, session.id, null)
        val ranked = QueueOrdering.rank(
            scores.filter { it.trackId in members && it.trackId in tracks }.map { Candidate(it.trackId, it.score, it.oldest, tracks.getValue(it.trackId).lastPlayedAt) },
            settings.current.tieBreak,
        )
        // Las que ahora incumplen la repetición se saltan SIN perder sus votos: se reevalúan en la siguiente reserva.
        val pick = ranked.firstOrNull { ctx.playBlocker(tracks.getValue(it.trackId)) == null } ?: return null
        return QueueEntry(musicSessionId = session.id, trackId = pick.trackId, kind = "VOTED", status = "RESERVED", createdAt = now, createdBy = "votes", reservedAt = now)
            .let { it.copy(id = db.queue().insert(it)) }
    }

    /**
     * Las próximas [n] pistas de autorrelleno, en el orden en que sonarían: las menos recientes primero, respetando las reglas de
     * repetición y, si hay límite de artista, sin repetir artista dentro de la propia lista (cuando suene la primera, el artista
     * quedará bloqueado y la elección real coincidirá). La vista previa de la cola y la reserva usan esta misma función.
     */
    private suspend fun autofillPlan(session: MusicSession, now: Long, n: Int, exclude: Set<Long>): List<Track> {
        val s = settings.current
        val ctx = VoteContext.build(db, s, now, session.id, null)
        val artists = HashSet<String>()
        val plan = ArrayList<Track>(n)
        for (t in db.tracks().autofillCandidates(session.id, AUTOFILL_WINDOW)) {
            if (plan.size == n) break
            if (t.id in exclude || ctx.playBlocker(t) != null) continue
            val artist = Text.normalize(t.artist)
            if (s.artistRepeatCount > 0 && artist.isNotEmpty() && !artists.add(artist)) continue
            plan += t
        }
        return plan
    }

    private suspend fun reserveAutofill(session: MusicSession, now: Long): QueueEntry? {
        val candidates = db.tracks().autofillCandidates(session.id, AUTOFILL_WINDOW)
        if (candidates.isEmpty()) return null
        val playing = db.queue().playing()?.trackId
        // Primero respetando las reglas de repetición; si el catálogo es tan pequeño que no queda nada, se relajan.
        val pick = autofillPlan(session, now, 1, emptySet()).firstOrNull()
            ?: candidates.firstOrNull { it.id != playing }
            ?: candidates.first()
        return QueueEntry(musicSessionId = session.id, trackId = pick.id, kind = "AUTOFILL", status = "RESERVED", createdAt = now, createdBy = "autofill", reservedAt = now)
            .let { it.copy(id = db.queue().insert(it)) }
    }

    /** RESERVED → PLAYING. Consume los votos de la pista. Falla si ya hay otra sonando. */
    suspend fun start(entryId: Long): QueueEntry = writer.write {
        val e = db.queue().get(entryId) ?: throw ApiError.notFound()
        if (e.status != "RESERVED") throw ApiError.conflict("NOT_RESERVED", "La entrada no está reservada")
        val now = clock.nowMs()
        val votes = db.votes().scoreOf(e.musicSessionId, e.trackId)
        if (db.queue().startIf(e.id, now, votes) == 0) throw ApiError.conflict("ALREADY_PLAYING", "Ya hay otra canción sonando")
        ledger.consume(e.musicSessionId, e.trackId)
        db.tracks().markPlayed(e.trackId, now)
        queueChanged(true)
        db.queue().get(entryId)!!
    }

    suspend fun finish(entryId: Long): QueueEntry = writer.write {
        val e = db.queue().get(entryId) ?: throw ApiError.notFound()
        if (e.status != "PLAYING") throw ApiError.conflict("NOT_PLAYING", "La entrada no está sonando")
        db.queue().update(e.copy(status = "PLAYED", endedAt = clock.nowMs()))
        db.tracks().resetFailures(e.trackId)
        queueChanged(false)
        db.queue().get(entryId)!!
    }

    /**
     * Error de reproducción o *watchdog*: la entrada pasa a FAILED y se avanza a la siguiente. Con 2 fallos seguidos de la
     * misma pista se marca no disponible (PLAY_ERROR) y se anulan sus votos. Devuelve cuántos fallos seguidos lleva la cola.
     */
    suspend fun fail(entryId: Long, error: String): FailOutcome = writer.write {
        val e = db.queue().get(entryId) ?: throw ApiError.notFound()
        if (e.status != "PLAYING" && e.status != "RESERVED") throw ApiError.conflict("NOT_ACTIVE", "La entrada no está activa")
        val now = clock.nowMs()
        db.queue().update(e.copy(status = "FAILED", endedAt = now, error = error.take(300)))
        db.tracks().addFailure(e.trackId)
        val track = db.tracks().get(e.trackId)!!
        val disabled = track.playFailCount >= MAX_TRACK_FAILURES
        if (disabled) {
            db.tracks().markUnplayable(track.id, "PLAY_ERROR")
            db.sessions().active()?.let { ledger.voidForTracks(it.id, listOf(track.id), "TRACK_UNAVAILABLE") }
            audit.record("system", "TRACK_PLAY_ERROR", "track:${track.id}", "marcada no disponible tras ${track.playFailCount} fallos")
        }
        reserveNextIn(this)
        queueChanged(true)
        FailOutcome(db.queue().lastOutcomes(MAX_CONSECUTIVE).takeWhile { it == "FAILED" }.size, disabled)
    }

    /** Salta la canción que suena (acción del administrador) y reserva la siguiente. */
    suspend fun skipCurrent(reason: String = "ADMIN_SKIP"): QueueEntry? = writer.write {
        val e = db.queue().playing() ?: return@write null
        db.queue().update(e.copy(status = "SKIPPED", endedAt = clock.nowMs(), endReason = reason))
        audit.record("admin", "QUEUE_SKIP", "track:${e.trackId}", reason)
        reserveNextIn(this)
        queueChanged(true)
        e
    }

    // ---------------------------------------------------------------- acciones de administración

    suspend fun addAdmin(trackId: Long, mode: String, confirm: Boolean): QueueEntry = writer.write {
        if (mode !in setOf("END", "PRIORITY", "NOW")) throw ApiError.validation("mode debe ser END, PRIORITY o NOW")
        val session = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna sesión en marcha")
        val track = db.tracks().get(trackId) ?: throw ApiError.notFound()
        if (!track.available || track.blocked) throw ApiError.conflict("TRACK_UNAVAILABLE", "La canción no se puede reproducir")
        val now = clock.nowMs()

        val entry = if (mode == "NOW") {
            if (!confirm) throw ApiError("CONFIRMATION_REQUIRED", 400, "Reproducir ahora interrumpe la canción actual: confirma la acción")
            db.queue().reserved()?.let {
                // Una reservada manual vuelve a pendiente; una votada o de autorrelleno se cancela.
                if (it.kind == "ADMIN") db.queue().update(it.copy(status = "PENDING", reservedAt = null))
                else db.queue().update(it.copy(status = "SKIPPED", endedAt = now, endReason = "ADMIN_PLAY_NOW"))
            }
            db.queue().playing()?.let { db.queue().update(it.copy(status = "SKIPPED", endedAt = now, endReason = "ADMIN_PLAY_NOW")) }
            val votes = db.votes().scoreOf(session.id, trackId)
            val e = QueueEntry(
                musicSessionId = session.id, trackId = trackId, kind = "ADMIN", lane = "END", status = "PLAYING",
                createdAt = now, createdBy = "admin", startedAt = now, voteCountAtStart = votes,
            ).let { it.copy(id = db.queue().insert(it)) }
            ledger.consume(session.id, trackId)
            db.tracks().markPlayed(trackId, now)
            e
        } else {
            if (db.queue().pendingAdmin(session.id).size >= MAX_ADMIN_PENDING) throw ApiError.conflict("ADMIN_QUEUE_FULL", "Hay demasiadas canciones manuales pendientes")
            val lane = if (mode == "PRIORITY") "PRIORITY" else "END"
            QueueEntry(
                musicSessionId = session.id, trackId = trackId, kind = "ADMIN", lane = lane,
                position = db.queue().maxPosition(session.id, lane) + 1, status = "PENDING", createdAt = now, createdBy = "admin",
            ).let { it.copy(id = db.queue().insert(it)) }
        }
        audit.record("admin", "QUEUE_ADD_$mode", "track:$trackId", "${track.artist} - ${track.title}")
        if (mode == "NOW") reserveNextIn(this) else reserveIfIdle(this) // “ahora” cancela la reservada: se reserva otra
        queueChanged(mode == "NOW")
        entry
    }

    /** Solo las entradas manuales se retiran; las votadas se quitan sacándolas del catálogo o bloqueándolas. */
    suspend fun removeAdmin(entryId: Long) = writer.write {
        val e = db.queue().get(entryId) ?: throw ApiError.notFound()
        if (e.kind != "ADMIN" || (e.status != "PENDING" && e.status != "RESERVED")) {
            throw ApiError.conflict("NOT_REMOVABLE", "Solo se pueden retirar canciones añadidas a mano que aún no han sonado")
        }
        db.queue().update(e.copy(status = "SKIPPED", endedAt = clock.nowMs(), endReason = "ADMIN_REMOVED"))
        audit.record("admin", "QUEUE_REMOVE", "track:${e.trackId}")
        if (e.status == "RESERVED") reserveNextIn(this)
        queueChanged(false)
    }

    /** Intercambia la posición con la vecina del mismo carril. */
    suspend fun move(entryId: Long, direction: String) = writer.write {
        if (direction != "UP" && direction != "DOWN") throw ApiError.validation("direction debe ser UP o DOWN")
        val e = db.queue().get(entryId) ?: throw ApiError.notFound()
        if (e.kind != "ADMIN" || e.status != "PENDING") throw ApiError.conflict("NOT_MOVABLE", "Solo se pueden mover canciones manuales pendientes")
        val lane = db.queue().pendingAdmin(e.musicSessionId).filter { it.lane == e.lane }
        val i = lane.indexOfFirst { it.id == e.id }
        val other = lane.getOrNull(if (direction == "UP") i - 1 else i + 1) ?: return@write
        db.queue().update(e.copy(position = other.position))
        db.queue().update(other.copy(position = e.position))
        // Con posiciones repetidas (no debería ocurrir) el orden por id seguiría siendo determinista.
        audit.record("admin", "QUEUE_MOVE", "track:${e.trackId}", direction)
        queueChanged(false)
    }

    // ---------------------------------------------------------------- ganchos desde otros módulos (dentro de su transacción)

    /** Pistas que salen del catálogo de la sesión: votos anulados con reembolso y reserva cancelada. La que suena no se interrumpe. */
    internal suspend fun onTracksLeftCatalog(scope: DomainWriter.Scope, sessionId: Long, trackIds: Collection<Long>) {
        if (trackIds.isEmpty()) return
        val voided = ledger.voidForTracks(sessionId, trackIds, "TRACK_REMOVED_FROM_CATALOG")
        val cancelled = cancelReservedFor(trackIds.toSet(), "CATALOG_CHANGED", onlyAutomatic = true)
        if (cancelled) reserveNextIn(scope)
        if (voided > 0 || cancelled) scope.queueChanged(true)
    }

    /** Pistas que dejan de poder reproducirse (bloqueo, archivo desaparecido…). */
    internal suspend fun onTracksUnplayable(scope: DomainWriter.Scope, trackIds: Collection<Long>, reason: String) {
        val session = db.sessions().active() ?: return
        if (trackIds.isEmpty()) return
        val voided = ledger.voidForTracks(session.id, trackIds, reason)
        val cancelled = cancelReservedFor(trackIds.toSet(), "TRACK_UNAVAILABLE", onlyAutomatic = false)
        if (cancelled) reserveNextIn(scope)
        if (voided > 0 || cancelled) scope.queueChanged(true)
    }

    /**
     * Cambio o fin de sesión (docs/themes.md §4). Los votos de [old] se anulan con reembolso. La reservada se cancela
     * salvo una manual con `KEEP`. La que suena sigue si `FINISH_CURRENT`. Las manuales pendientes se descartan (`CLEAR`)
     * o pasan a la sesión nueva (`KEEP`); si no hay sesión nueva siempre se descartan.
     */
    internal suspend fun transition(scope: DomainWriter.Scope, old: MusicSession, newSessionId: Long?, t: Transition) {
        val now = clock.nowMs()
        val keep = t.adminEntries == "KEEP" && newSessionId != null
        ledger.voidSession(old.id, "SESSION_ENDED")
        db.queue().reserved()?.let { r ->
            if (r.kind == "ADMIN" && keep) db.queue().update(r.copy(status = "PENDING", reservedAt = null, musicSessionId = newSessionId!!))
            else db.queue().update(r.copy(status = "SKIPPED", endedAt = now, endReason = "SESSION_CHANGED"))
        }
        if (t.current == "SKIP_NOW") {
            db.queue().playing()?.let { db.queue().update(it.copy(status = "SKIPPED", endedAt = now, endReason = "SESSION_CHANGED")) }
        }
        for (e in db.queue().pendingAdmin(old.id)) {
            if (keep) db.queue().reassign(e.id, newSessionId!!)
            else db.queue().update(e.copy(status = "SKIPPED", endedAt = now, endReason = "SESSION_CHANGED"))
        }
        reserveNextIn(scope)
        scope.queueChanged(true)
    }

    /** Arranque del proceso: nada puede seguir sonando ni reservado de la ejecución anterior (docs §5.6). */
    suspend fun recover() = writer.write {
        val now = clock.nowMs()
        var touched = 0
        for (e in db.queue().inFlight()) {
            touched++
            when {
                e.status == "PLAYING" -> db.queue().update(e.copy(status = "SKIPPED", endedAt = now, endReason = "RESTART"))
                e.kind == "ADMIN" -> db.queue().update(e.copy(status = "PENDING", reservedAt = null))
                else -> db.queue().update(e.copy(status = "SKIPPED", endedAt = now, endReason = "RESTART"))
            }
        }
        if (settings.current.queuePersistence == "CLEAR_ON_RESTART") {
            for (e in db.queue().allPendingAdmin()) {
                touched++
                db.queue().update(e.copy(status = "SKIPPED", endedAt = now, endReason = "RESTART"))
            }
        }
        if (touched > 0) audit.record("system", "QUEUE_RECOVERED", details = "$touched entradas")
    }

    // ---------------------------------------------------------------- internos

    private suspend fun cancelReservedFor(trackIds: Set<Long>, reason: String, onlyAutomatic: Boolean): Boolean {
        val r = db.queue().reserved() ?: return false
        if (r.trackId !in trackIds || (onlyAutomatic && r.kind == "ADMIN")) return false
        db.queue().update(r.copy(status = "SKIPPED", endedAt = clock.nowMs(), endReason = reason))
        return true
    }

    /** Vuelve a publicar la cola: los ajustes (autorrelleno, puntuaciones) cambian lo que se ve sin que cambie ninguna entrada. */
    suspend fun republish() = writer.write { queueChanged(true) }

    /** Publica la cola (y, si cambiaron votos, las puntuaciones) como estados completos tras el commit. */
    internal suspend fun DomainWriter.Scope.queueChanged(votes: Boolean) {
        emit("queue.updated", ApiJson.encodeToJsonElement(QueueState.serializer(), state(admin = false)))
        if (votes) emit("votes.updated", votesPayload())
    }

    private fun Track.toQueueTrack() = QueueTrack(id, title, artist, album, durationMs, releaseYearManual ?: releaseYear)

    private companion object {
        const val MAX_PUBLIC = 50
        const val MAX_ADMIN_PENDING = 100
        const val AUTOFILL_WINDOW = 200

        /** Con menos pendientes que esto, la cola muestra por adelantado las del autorrelleno. */
        const val AUTOFILL_AHEAD = 5
        const val MAX_TRACK_FAILURES = 2
        const val MAX_CONSECUTIVE = 5
    }
}
