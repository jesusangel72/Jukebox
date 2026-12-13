package app.jukebox.voting

import app.jukebox.errors.ApiError
import app.jukebox.library.Page
import app.jukebox.library.TagRef
import app.jukebox.library.TrackQuery
import app.jukebox.library.TrackService
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.Vote
import app.jukebox.persistence.ActiveVote
import app.jukebox.queue.QueueService
import app.jukebox.settings.SettingsService
import app.jukebox.time.Clock
import kotlinx.serialization.Serializable

@Serializable
data class Cooldown(val intervalMs: Long, val remainingMs: Long)

@Serializable
data class VoteResult(
    val trackId: Long,
    val castAt: Long,
    val cooldown: Cooldown,
    /** Solo si `showScores`. */
    val score: Int? = null,
    /** 0 = es la siguiente; n = puesto en la cola de pendientes. Solo si `showScores`. */
    val position: Int? = null,
    /** La petición repetía una clave de idempotencia: se devuelve el resultado original sin votar de nuevo. */
    val replayed: Boolean = false,
)

@Serializable
data class PublicSession(val id: Long, val themeName: String, val description: String? = null, val startedAt: Long)

@Serializable
data class MyVoteInfo(val trackId: Long, val count: Int)

@Serializable
data class ClientInfo(val cooldown: Cooldown, val votes: List<MyVoteInfo> = emptyList())

@Serializable
data class UiInfo(val showScores: Boolean, val filterCategories: List<String>)

@Serializable
data class CatalogTag(val id: Long, val name: String, val category: String, val color: String?, val icon: String?, val trackCount: Int)

@Serializable
data class SessionInfoForClient(val serverTime: Long, val musicSession: PublicSession?, val client: ClientInfo, val ui: UiInfo)

@Serializable
data class CatalogItem(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val year: Int? = null,
    val tags: List<TagRef> = emptyList(),
    /** VOTABLE | QUEUED | MY_VOTE | CURRENT | NEXT | RECENTLY_PLAYED | ARTIST_COOLDOWN | QUEUE_FULL */
    val voteState: String,
    val score: Int? = null,
    /** Votos vigentes de este cliente en la pista (solo si tiene alguno). */
    val myVotes: Int? = null,
)

/**
 * Votación (docs/voting-rules.md §3). `cast` es una única transacción `BEGIN IMMEDIATE`: o se acepta entero o no cambia nada
 * (tampoco el cooldown). La web solo envía la intención; todas las reglas se deciden aquí.
 */
class VotingService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val clock: Clock,
    private val settings: SettingsService,
    private val queue: QueueService,
    private val tracks: TrackService,
) {
    suspend fun cast(ip: String, trackId: Long, idempotencyKey: String?): VoteResult = writer.write {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length > MAX_KEY)) throw ApiError.validation("Idempotency-Key no válida")
        val s = settings.current
        val now = clock.nowMs()

        // 0. Reintento de una petición ya procesada: se devuelve el resultado original.
        idempotencyKey?.let { key -> db.votes().byKey(ip, key) }?.let { return@write result(it.trackId, it.castAt, ip, now, replayed = true) }

        // 1–3. Sesión, catálogo y disponibilidad.
        val session = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna fiesta activa")
        val track = db.tracks().get(trackId)
        if (track == null || db.sessions().members(session.id, listOf(trackId)).isEmpty()) {
            throw ApiError.conflict("TRACK_NOT_VOTABLE", "Esa canción no se puede votar ahora")
        }
        if (!track.available || track.blocked) throw ApiError.conflict("TRACK_UNAVAILABLE", "Esa canción no está disponible")

        // 4–8. Estado de la cola y repeticiones (el mismo cálculo que alimenta `voteState` del catálogo).
        VoteContext.build(db, s, now, session.id, ip).blocker(track)?.let { throw it.toError() }

        // 9. Cooldown atómico: una sola sentencia condicional dentro de esta misma transacción.
        db.clients().touch(ip, now)
        if (db.clients().tryVote(ip, now, s.voteIntervalMs) == 0) {
            val last = db.clients().get(ip)?.lastVoteAt ?: now
            throw ApiError("COOLDOWN_ACTIVE", 429, "Aún no puedes votar otra vez", retryAfterMs = (last + s.voteIntervalMs - now).coerceAtLeast(1))
        }

        val voteId = db.votes().insert(Vote(musicSessionId = session.id, clientIp = ip, trackId = trackId, castAt = now, idempotencyKey = idempotencyKey))
        db.votes().putActive(ActiveVote(session.id, ip, voteId, trackId, now))

        with(queue) {
            reserveIfIdle(this@write)
            this@write.queueChanged(true)
        }
        result(trackId, now, ip, now, replayed = false)
    }

    /** Datos de la sesión para un cliente: fiesta activa, su cooldown y su voto vigente. */
    suspend fun clientSession(ip: String): SessionInfoForClient {
        val s = settings.current
        val now = clock.nowMs()
        val session = db.sessions().active()
        return SessionInfoForClient(
            serverTime = now,
            musicSession = session?.let { PublicSession(it.id, it.themeNameSnapshot, it.descriptionSnapshot, it.startedAt) },
            client = ClientInfo(cooldown(ip, now), session?.let { db.votes().activeOf(it.id, ip) }.orEmpty().map { MyVoteInfo(it.trackId, it.score) }),
            ui = UiInfo(s.showScores, s.publicFilterCategories),
        )
    }

    /** Catálogo votable de la sesión con el estado de voto de cada pista *para este cliente*. */
    suspend fun catalog(ip: String, query: TrackQuery, page: Int, pageSize: Int): Page<CatalogItem> {
        val s = settings.current
        val now = clock.nowMs()
        val session = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna fiesta activa")
        val found = tracks.searchCatalog(session.id, query, page, pageSize)
        val ctx = VoteContext.build(db, s, now, session.id, ip)
        val scores = db.votes().scores(session.id).associate { it.trackId to it.score }
        val queuedByAdmin = db.queue().pendingAdmin(session.id).map { it.trackId }.toSet()
        val tags = db.tags().forTracks(found.items.map { it.id }).filter { it.active }.groupBy { it.trackId }
        return Page(
            found.items.map { t ->
                CatalogItem(
                    id = t.id, title = t.title, artist = t.artist, album = t.album, durationMs = t.durationMs,
                    year = t.releaseYearManual ?: t.releaseYear,
                    tags = tags[t.id].orEmpty().map { TagRef(it.tagId, it.name, it.category, it.color, it.icon) },
                    voteState = ctx.blocker(t)?.state ?: when {
                        ctx.myVotesFor(t.id) > 0 -> "MY_VOTE" // informativo: se puede votar otra vez
                        t.id in scores || t.id in queuedByAdmin -> "QUEUED"
                        else -> "VOTABLE"
                    },
                    myVotes = ctx.myVotesFor(t.id).takeIf { it > 0 },
                    score = if (s.showScores) scores[t.id] ?: 0 else null,
                )
            },
            page, pageSize, found.total,
        )
    }

    /** Etiquetas para filtrar: solo categorías públicas, activas y con pistas votables ahora (el recuento es del catálogo, no de la biblioteca). */
    suspend fun catalogTags(): List<CatalogTag> {
        val session = db.sessions().active() ?: throw ApiError.conflict("SESSION_INACTIVE", "No hay ninguna fiesta activa")
        val categories = settings.current.publicFilterCategories
        return db.tracks().catalogTagCounts(session.id).filter { it.category in categories }
            .map { CatalogTag(it.id, it.name, it.category, it.color, it.icon, it.trackCount) }
            .sortedBy { categories.indexOf(it.category) } // estable: dentro de la categoría queda el orden alfabético de la consulta
    }

    private suspend fun cooldown(ip: String, now: Long): Cooldown {
        val interval = settings.current.voteIntervalMs
        val last = db.clients().get(ip)?.lastVoteAt
        return Cooldown(interval, if (last == null) 0 else (last + interval - now).coerceAtLeast(0))
    }

    private suspend fun result(trackId: Long, castAt: Long, ip: String, now: Long, replayed: Boolean): VoteResult {
        val show = settings.current.showScores
        val state = if (show) queue.state() else null
        val position = state?.let { st ->
            if (st.next?.track?.id == trackId) 0 else st.pending.firstOrNull { it.track.id == trackId }?.position
        }
        val score = if (show) db.sessions().active()?.let { db.votes().scoreOf(it.id, trackId) } else null
        return VoteResult(trackId, castAt, cooldown(ip, now), score, position, replayed)
    }

    private companion object {
        const val MAX_KEY = 64
    }
}
