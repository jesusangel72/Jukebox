package app.jukebox

import app.jukebox.admin.AdminAuth
import app.jukebox.admin.AttemptThrottle
import app.jukebox.admin.AuditService
import app.jukebox.covers.CoverFinder
import app.jukebox.covers.CoverService
import app.jukebox.events.EventBus
import app.jukebox.events.StateRegistry
import app.jukebox.library.LibraryIndexer
import app.jukebox.library.LibrarySource
import app.jukebox.library.ScanProgress
import app.jukebox.library.TrackService
import app.jukebox.metadata.MetadataFinder
import app.jukebox.playback.NoPlayerEngine
import app.jukebox.playback.PlaybackController
import app.jukebox.playback.PlaybackDto
import app.jukebox.playback.PlayerEngine
import app.jukebox.queue.QueueService
import app.jukebox.settings.SettingsService
import app.jukebox.tags.TagService
import app.jukebox.voting.VoteLedger
import app.jukebox.voting.VotingService
import app.jukebox.themes.SessionService
import app.jukebox.themes.ThemeService
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Límites de la capa pública (docs/security.md). Valores por defecto razonables para una LAN de decenas de clientes. */
data class ServerLimits(
    val requestBurst: Int = 60,
    val requestsPerSec: Double = 5.0,
    val maxBodyBytes: Long = 64 * 1024,
    val maxWsPerIp: Int = 8,
    val maxWsTotal: Int = 200,
    val heartbeatMs: Long = 15_000,
)

val ApiJson = Json {
    explicitNulls = false
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Raíz de composición del dominio. No conoce Ktor ni Android. */
class Jukebox(
    val db: AppDatabase,
    val clock: Clock = Clock.System,
    val limits: ServerLimits = ServerLimits(),
    authIterations: Int = AdminAuth.DEFAULT_ITERATIONS,
    authThrottle: AttemptThrottle = AttemptThrottle(clock),
    player: PlayerEngine = NoPlayerEngine,
    coverFinder: CoverFinder? = null,
    metadataFinder: MetadataFinder? = null,
) {
    val startedAt: Long = clock.nowMs()
    val events = EventBus(clock)
    val state = StateRegistry(events)
    val writer = DomainWriter(db, events)
    val audit = AuditService(db, clock)
    val adminAuth = AdminAuth(db, writer, audit, clock, authThrottle, authIterations)

    /** Trabajos en segundo plano del dominio (escaneos). El anfitrión puede cancelarlo al apagar. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Fuente de música configurada por el anfitrión (carpeta SAF en Android, carpeta en el dev-server). */
    @Volatile
    var librarySource: LibrarySource? = null

    val settings = SettingsService(db, writer, audit)
    val tags = TagService(db, writer, audit, clock)
    val queue = QueueService(db, writer, audit, clock, settings, VoteLedger(db, clock))
    val indexer = LibraryIndexer(db, writer, tags, audit, events, clock, queue)
    val tracks = TrackService(db, writer, audit, clock, queue, tags, metadataFinder, { librarySource }) { indexer.isRunning }
    val sessions = SessionService(db, writer, audit, clock, queue) { settings.current.minCatalogSize }
    val themes = ThemeService(db, writer, audit, clock, tags, sessions) { settings.current.minCatalogSize }
    val voting = VotingService(db, writer, clock, settings, queue, tracks)

    /** El anfitrión lo pone en marcha con `covers.start(scope)`. Sin `coverFinder` no sale a Internet. */
    val covers = CoverService(db, writer, audit, clock, settings, { librarySource }, coverFinder)

    /** El anfitrión lo pone en marcha con `playback.start(scope)` tras [start]; sin motor de audio nada suena. */
    val playback = PlaybackController(db, queue, settings, audit, clock, events, player)

    init {
        state.register("playback") { ApiJson.encodeToJsonElement(PlaybackDto.serializer(), playback.snapshot(admin = false)) }
        state.register("server") { buildJsonObject { put("time", clock.nowMs()) } }
        state.register("session") { sessions.publicState() }
        state.register("queue") { ApiJson.encodeToJsonElement(app.jukebox.queue.QueueState.serializer(), queue.state()) }
        state.register("library", adminOnly = true) {
            buildJsonObject {
                put("tracks", db.tracks().count())
                put("available", db.tracks().countAvailable())
                put("unavailable", db.tracks().countUnavailable())
                put("source", librarySource?.label ?: "")
                put("scan", ApiJson.encodeToJsonElement(ScanProgress.serializer(), indexer.progress.value))
            }
        }
    }

    /** Inicialización asíncrona previa a aceptar peticiones (código de alta de administrador, etc.). */
    suspend fun start(fixedSetupCode: String? = null) {
        adminAuth.init(fixedSetupCode)
        settings.load()
        queue.recover()
        tags.seedDefaults()
        themes.seedDefaults()
    }
}
