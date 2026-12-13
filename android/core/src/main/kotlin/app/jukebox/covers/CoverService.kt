package app.jukebox.covers

import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.library.LibraryFile
import app.jukebox.library.LibrarySource
import app.jukebox.persistence.AlbumCover
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.Track
import app.jukebox.settings.SettingsService
import app.jukebox.time.Clock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
data class CoverStatus(val albums: Int, val withCover: Int, val notFound: Int, val pending: Int, val running: Boolean, val onlineEnabled: Boolean)

/** Un álbum (o canción suelta) sin portada, con una pista cualquiera para gestionarlo desde el cliente. `pending` = aún sin buscar; `false` = buscada y no encontrada. */
@Serializable
data class MissingCover(val trackId: Long, val artist: String, val album: String, val title: String, val pending: Boolean)

/**
 * Portadas de álbum. Prioridad: MANUAL (administrador) > EMBEDDED (dentro del archivo) > ONLINE (descargada).
 * El relleno automático es en segundo plano y nunca bloquea nada: sin Internet se queda con lo que hay y reintenta más tarde.
 * Sin [finder] (pruebas, dev-server sin `JUKEBOX_COVERS=1`) no sale a Internet jamás.
 */
class CoverService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val settings: SettingsService,
    private val source: () -> LibrarySource?,
    private val finder: CoverFinder? = null,
    private val throttleMs: Long = 3_000, // iTunes Search admite ~20 consultas/min
) {
    private val running = AtomicBoolean(false)
    private val refreshMissing = AtomicBoolean(false) // vuelve a buscar las que no la tienen, sin esperar al reintento
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val embeddedChecked = HashSet<String>() // los archivos se leen una vez por arranque, no cada 10 min

    fun kick() { kicks.trySend(Unit) }

    /** Vuelve a buscar la portada de los álbumes y canciones sueltas que no la tienen (también los «sin encontrar»); las que ya la tienen no se tocan. */
    fun refreshMissing() { refreshMissing.set(true); kick() }

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            runCatching { fillMissing() }
            withTimeoutOrNull(RECHECK_MS) { kicks.receive() }
        }
    }

    /** Portada de la pista: su anulación particular si la tiene; si no, la de su álbum. null si no hay ninguna. */
    suspend fun forTrack(trackId: Long): AlbumCover? {
        val t = db.tracks().get(trackId) ?: return null
        val key = if (t.album.isEmpty()) CoverKey.of(t.artist, t.album, t.title) else CoverKey.forTrack(trackId)
        return (db.covers().get(key) ?: db.covers().get(CoverKey.of(t.artist, t.album, t.title)))?.takeIf { it.source != NONE }
    }

    suspend fun status(): CoverStatus {
        val meta = db.covers().meta().associateBy { it.albumKey }
        val keys = db.covers().albums().map { CoverKey.of(it.artist, it.album, it.title) }.toSet()
        return CoverStatus(
            albums = keys.size,
            withCover = keys.count { meta[it]?.let { m -> m.source != NONE } == true },
            notFound = keys.count { meta[it]?.source == NONE },
            pending = keys.count { it !in meta },
            running = running.get(),
            onlineEnabled = finder != null && settings.current.coverAutoFetch,
        )
    }

    /** Álbumes y canciones sueltas sin portada: los aún sin buscar y los marcados «sin encontrar». */
    suspend fun missing(): List<MissingCover> {
        val meta = db.covers().meta().associateBy { it.albumKey }
        return db.covers().albums().mapNotNull { a ->
            when (meta[CoverKey.of(a.artist, a.album, a.title)]?.source) {
                null -> MissingCover(a.trackId, a.artist, a.album, a.title, pending = true)
                NONE -> MissingCover(a.trackId, a.artist, a.album, a.title, pending = false)
                else -> null
            }
        }
    }

    /** Sube una portada a mano. Con [trackOnly] vale solo para esa pista; si no, para todo su álbum. Sustituye a cualquier otra. */
    suspend fun assign(trackId: Long, bytes: ByteArray, trackOnly: Boolean = false): AlbumCover {
        val mime = validate(bytes)
        val t = db.tracks().get(trackId) ?: throw ApiError.notFound()
        val cover = cover(key(t, trackOnly), MANUAL, mime, bytes)
        writer.write {
            db.covers().put(cover)
            audit.record("admin", "COVER_ASSIGNED", "track:$trackId", "${t.artist} — ${t.album.ifEmpty { t.title }} (${bytes.size} bytes)${if (trackOnly) ", scope:track" else ""}")
            emit("covers.updated")
        }
        return cover
    }

    /** Quita la portada. Álbum: queda «sin portada» para que el relleno no repita la misma. Pista: se elimina la anulación y vuelve a verse la del álbum. */
    suspend fun remove(trackId: Long, trackOnly: Boolean = false) {
        val t = db.tracks().get(trackId) ?: throw ApiError.notFound()
        writer.write {
            if (trackOnly) db.covers().delete(CoverKey.forTrack(trackId))
            else db.covers().put(cover(CoverKey.of(t.artist, t.album, t.title), NONE, "", ByteArray(0)))
            audit.record("admin", "COVER_REMOVED", "track:$trackId", "${t.artist} — ${t.album.ifEmpty { t.title }}${if (trackOnly) ", scope:track" else ""}")
            emit("covers.updated")
        }
    }

    /** Búsqueda en Internet pedida por el administrador. Con [trackOnly] guarda el resultado solo para esa pista. `false` = no existe. */
    suspend fun fetchNow(trackId: Long, trackOnly: Boolean = false): Boolean {
        val f = finder ?: throw ApiError.conflict("COVER_LOOKUP_DISABLED", "La búsqueda de portadas en Internet no está disponible")
        val t = db.tracks().get(trackId) ?: throw ApiError.notFound()
        val bytes = try {
            f.find(t.artist, t.title)
        } catch (e: IOException) {
            throw ApiError("COVER_LOOKUP_FAILED", 502, "No se pudo consultar Internet: ${e.message}")
        } ?: return false
        val cover = cover(key(t, trackOnly), ONLINE, validate(bytes), bytes)
        writer.write {
            db.covers().put(cover)
            audit.record("admin", "COVER_FETCHED", "track:$trackId", "${t.artist} — ${t.album.ifEmpty { t.title }}${if (trackOnly) ", scope:track" else ""}")
            emit("covers.updated")
        }
        return true
    }

    /** Una pasada: portada incrustada para los álbumes sin ella y, si está permitido, búsqueda en Internet. Devuelve cuántas guardó. */
    suspend fun fillMissing(): Int {
        if (!running.compareAndSet(false, true)) return 0
        var stored = 0
        try {
            val retryMissing = refreshMissing.getAndSet(false)
            val have = db.covers().meta().associateBy { it.albumKey }
            val retryBefore = clock.nowMs() - RETRY_NOT_FOUND_MS
            val todo = db.covers().albums().map { CoverKey.of(it.artist, it.album, it.title) to it }.distinctBy { it.first }
                .filter { (key, _) -> have[key] == null || (have[key]!!.source == NONE && (retryMissing || have[key]!!.updatedAt < retryBefore)) }
            val canFetch = finder != null && settings.current.coverAutoFetch
            for ((key, a) in todo) {
                val embedded = if (embeddedChecked.add(key)) embedded(a.trackId) else null
                if (embedded != null) {
                    put(cover(key, EMBEDDED, ImageSniffer.mime(embedded)!!, embedded)); stored++
                } else if (finder != null && canFetch) {
                    val found = try { finder.find(a.artist, a.title) } catch (e: IOException) { break } // sin red: se reintenta en la próxima pasada
                    val mime = found?.let { ImageSniffer.mime(it) }
                    if (found != null && mime != null) { put(cover(key, ONLINE, mime, found)); stored++ }
                    else if (have[key]?.source.let { it == null || it == NONE }) put(cover(key, NONE, "", ByteArray(0))) // solo se marca «sin encontrar» si aún no tiene portada
                    delay(throttleMs)
                }
                if (stored > 0 && stored % 25 == 0) announce()
            }
        } finally {
            running.set(false)
        }
        if (stored > 0) announce()
        return stored
    }

    private suspend fun embedded(trackId: Long): ByteArray? {
        val src = source() ?: return null
        val t = db.tracks().get(trackId) ?: return null
        val uri = t.uri ?: return null
        val bytes = runCatching { src.embeddedCover(LibraryFile(uri, t.title, t.sizeBytes, t.fileMtime)) }.getOrNull() ?: return null
        return bytes.takeIf { it.size <= ImageSniffer.MAX_BYTES && ImageSniffer.mime(it) != null }
    }

    private suspend fun put(c: AlbumCover) = writer.write { db.covers().put(c) }
    private suspend fun announce() = writer.write { emit("covers.updated") }

    private fun validate(bytes: ByteArray): String {
        if (bytes.isEmpty() || bytes.size > ImageSniffer.MAX_BYTES) throw ApiError.validation("La imagen debe pesar entre 1 B y 2 MiB")
        return ImageSniffer.mime(bytes) ?: throw ApiError.validation("Formato de imagen no válido (JPEG, PNG o WebP)")
    }

    private fun cover(key: String, source: String, mime: String, bytes: ByteArray) =
        AlbumCover(key, source, mime, bytes, Integer.toHexString(bytes.contentHashCode()) + "-" + bytes.size, clock.nowMs())

    /** Clave de la portada: la propia pista con [trackOnly]; si no, la de su álbum (o de la canción suelta). */
    private fun key(t: Track, trackOnly: Boolean) =
        if (trackOnly) CoverKey.forTrack(t.id) else CoverKey.of(t.artist, t.album, t.title)

    companion object {
        const val MANUAL = "MANUAL"
        const val EMBEDDED = "EMBEDDED"
        const val ONLINE = "ONLINE"
        const val NONE = "NONE"
        private const val RECHECK_MS = 10 * 60_000L
        private const val RETRY_NOT_FOUND_MS = 30L * 24 * 3600_000
    }
}
