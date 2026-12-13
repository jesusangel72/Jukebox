package app.jukebox.library

import app.jukebox.admin.AuditService
import app.jukebox.events.Event
import app.jukebox.events.EventBus
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.queue.QueueService
import app.jukebox.persistence.LocalTrackRow
import app.jukebox.persistence.Track
import app.jukebox.tags.TagService
import app.jukebox.time.Clock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Indexa la biblioteca sin perder datos del administrador (docs/architecture.md §6):
 *
 * - Ruta rápida: misma `uri` + mismo tamaño y fecha ⇒ no se lee el archivo.
 * - Identidad por huella: si el contenido ya existe con otra `uri` y la antigua ya no está ⇒ **movido** (mismo id, mismas etiquetas).
 *   Si la antigua sigue ahí ⇒ **duplicado** (se ignora).
 * - Misma `uri` con huella distinta pero mismos título/artista/álbum/duración ⇒ archivo reescrito (p. ej. etiquetas ID3):
 *   se conserva la identidad.
 * - Etiquetas **MANUAL** y `releaseYearManual` no se tocan nunca. Las **IMPORT** (sacadas del archivo) solo se crean al
 *   dar de alta la pista; las **INFERRED** de una búsqueda de metadatos sí se pueden sustituir en otra búsqueda.
 * - Lo que no aparece pasa a `available=false` (FILE_MISSING), nunca se borra. Si la fuente no es accesible, o devuelve 0
 *   archivos cuando había pistas, el escaneo se **aborta sin cambiar nada** (tarjeta SD retirada).
 */
class LibraryIndexer(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val tags: TagService,
    private val audit: AuditService,
    private val events: EventBus,
    private val clock: Clock,
    private val queue: QueueService,
) {
    private val running = AtomicBoolean(false)
    private val _progress = MutableStateFlow(ScanProgress())
    val progress: StateFlow<ScanProgress> = _progress
    val isRunning: Boolean get() = running.get()

    /** Reserva el escaneo (para devolver 409 de inmediato si ya hay otro en curso). */
    fun tryAcquire(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        _progress.value = ScanProgress(state = "RUNNING", startedAt = clock.nowMs()) // visible al instante, antes de que arranque la corrutina
        return true
    }

    /** Ejecuta un escaneo. Requiere haber llamado antes a [tryAcquire]; libera al terminar. */
    suspend fun scan(source: LibrarySource, allowEmpty: Boolean = false): ScanProgress {
        check(running.get()) { "scan() requiere tryAcquire()" }
        val started = clock.nowMs()
        _progress.value = ScanProgress(state = "RUNNING", startedAt = started)
        publish()
        try {
            val result = run(source, allowEmpty, started)
            _progress.value = result
            writer.write {
                audit.record("system", "LIBRARY_SCAN", source.label, summary(result))
                emit("library.updated", adminOnly = true)
            }
            return result
        } catch (e: LibraryUnavailableException) {
            return finish("ABORTED", started, "SOURCE_UNAVAILABLE: ${e.message}")
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            running.set(false)
            throw e
        } catch (e: Exception) {
            return finish("FAILED", started, e.message ?: e::class.simpleName)
        } finally {
            running.set(false)
            publish()
        }
    }

    private suspend fun finish(state: String, started: Long, message: String?): ScanProgress {
        val p = _progress.value.copy(state = state, startedAt = started, finishedAt = clock.nowMs(), message = message)
        _progress.value = p
        writer.write { audit.record("system", "LIBRARY_SCAN_$state", details = message) }
        return p
    }

    private suspend fun run(source: LibrarySource, allowEmpty: Boolean, started: Long): ScanProgress {
        val files = source.list()
        val rows = db.tracks().localRows(SOURCE)
        if (files.isEmpty() && rows.any { it.available } && !allowEmpty) {
            return ScanProgress(state = "ABORTED", startedAt = started, finishedAt = clock.nowMs(), message = "EMPTY_SCAN: la fuente no devolvió archivos pero hay pistas disponibles")
        }

        val byUri = HashMap<String, LocalTrackRow>().apply { rows.forEach { r -> r.uri?.let { put(it, r) } } }
        val byFingerprint = HashMap<String, LocalTrackRow>().apply { rows.forEach { put(it.sourceTrackId, it) } }
        val scanUris = files.mapTo(HashSet()) { it.uri }
        val seen = HashSet<Long>()
        var p = ScanProgress(state = "RUNNING", total = files.size, startedAt = started)

        for (batch in files.chunked(BATCH)) {
            val actions = ArrayList<Action>(batch.size)
            for (f in batch) {
                val action = decide(source, f, byUri, byFingerprint, scanUris)
                remember(action, f, byUri, byFingerprint)
                actions += action
            }
            p = apply(actions, p, seen)
            _progress.value = p
            publish()
            yield()
        }

        // Lo que no se ha visto pasa a desaparecido (y solo si el recorrido terminó bien).
        val missing = rows.filter { it.id !in seen && (it.available || it.unavailableReason != "FILE_MISSING") }.map { it.id }
        if (missing.isNotEmpty()) {
            writer.write {
                missing.chunked(CHUNK).forEach { db.tracks().markMissing(it, clock.nowMs()) }
                queue.onTracksUnplayable(this, missing, "TRACK_UNAVAILABLE") // sus votos se anulan con reembolso
            }
        }
        return p.copy(state = "DONE", missing = missing.size, processed = files.size, finishedAt = clock.nowMs())
    }

    /** Mantiene los índices en memoria coherentes con lo decidido, para detectar duplicados dentro del mismo escaneo. */
    private fun remember(a: Action, f: LibraryFile, byUri: MutableMap<String, LocalTrackRow>, byFp: MutableMap<String, LocalTrackRow>) {
        when (a) {
            is Action.Move -> {
                a.row.uri?.let { byUri.remove(it) }
                val r = a.row.copy(uri = f.uri)
                byUri[f.uri] = r; byFp[r.sourceTrackId] = r
            }
            is Action.Rewritten -> {
                byFp.remove(a.row.sourceTrackId)
                val r = a.row.copy(sourceTrackId = a.fingerprint)
                byUri[f.uri] = r; byFp[a.fingerprint] = r
            }
            is Action.New -> {
                val r = LocalTrackRow(-1, a.fingerprint, f.uri, f.sizeBytes, f.modifiedMs, true, null)
                byUri[f.uri] = r; byFp[a.fingerprint] = r
            }
            else -> Unit
        }
    }

    private sealed interface Action {
        data class Unchanged(val row: LocalTrackRow) : Action
        data class Refresh(val row: LocalTrackRow, val file: LibraryFile, val meta: AudioMetadata) : Action
        data class Move(val row: LocalTrackRow, val file: LibraryFile, val meta: AudioMetadata) : Action
        data class Rewritten(val row: LocalTrackRow, val file: LibraryFile, val meta: AudioMetadata, val fingerprint: String) : Action
        data class New(val file: LibraryFile, val meta: AudioMetadata, val fingerprint: String) : Action
        data object Duplicate : Action
        data class Failed(val file: LibraryFile, val row: LocalTrackRow?) : Action
    }

    private suspend fun decide(
        source: LibrarySource,
        f: LibraryFile,
        byUri: Map<String, LocalTrackRow>,
        byFingerprint: Map<String, LocalTrackRow>,
        scanUris: Set<String>,
    ): Action {
        val atUri = byUri[f.uri]
        if (atUri != null && atUri.sizeBytes == f.sizeBytes && atUri.fileMtime == f.modifiedMs) return Action.Unchanged(atUri)
        val fp = try {
            Fingerprint.of(source, f)
        } catch (e: IOException) {
            return Action.Failed(f, atUri)
        }
        val known = byFingerprint[fp]
        return when {
            known != null && known.uri == f.uri -> Action.Refresh(known, f, source.metadata(f))
            known != null && known.uri != null && known.uri in scanUris -> Action.Duplicate
            known != null -> Action.Move(known, f, source.metadata(f))
            else -> {
                val meta = source.metadata(f)
                // Mismo sitio, contenido distinto pero misma identidad lógica ⇒ el archivo se reescribió: conserva la pista.
                if (atUri != null && sameLogicalTrack(atUri, meta, f)) Action.Rewritten(atUri, f, meta, fp) else Action.New(f, meta, fp)
            }
        }
    }

    private suspend fun sameLogicalTrack(row: LocalTrackRow, meta: AudioMetadata, f: LibraryFile): Boolean {
        val old = db.tracks().get(row.id) ?: return false
        return old.searchText == searchText(meta, f) && kotlin.math.abs(old.durationMs - meta.durationMs) <= 1000
    }

    /** Aplica un lote de acciones en una sola transacción. */
    private suspend fun apply(actions: List<Action>, start: ScanProgress, seen: MutableSet<Long>): ScanProgress {
        var p = start
        val now = clock.nowMs()
        writer.write {
            val present = ArrayList<Long>()
            for (a in actions) {
                p = p.copy(processed = p.processed + 1)
                when (a) {
                    is Action.Unchanged -> {
                        seen += a.row.id
                        if (!a.row.available && a.row.unavailableReason == "FILE_MISSING") present += a.row.id
                    }
                    is Action.Refresh -> { seen += a.row.id; refresh(a.row, a.file, a.meta, null, now); p = p.copy(updated = p.updated + 1) }
                    is Action.Rewritten -> { seen += a.row.id; refresh(a.row, a.file, a.meta, a.fingerprint, now); p = p.copy(updated = p.updated + 1) }
                    is Action.Move -> { seen += a.row.id; refresh(a.row, a.file, a.meta, null, now); p = p.copy(moved = p.moved + 1) }
                    is Action.New -> { seen += create(a, now); p = p.copy(added = p.added + 1) }
                    Action.Duplicate -> p = p.copy(duplicates = p.duplicates + 1)
                    is Action.Failed -> { a.row?.let { seen += it.id }; p = p.copy(errors = p.errors + 1) }
                }
            }
            if (present.isNotEmpty()) db.tracks().markPresent(present, now)
        }
        return p
    }

    private suspend fun refresh(row: LocalTrackRow, f: LibraryFile, meta: AudioMetadata, newFingerprint: String?, now: Long) {
        val t = db.tracks().get(row.id) ?: return
        db.tracks().update(
            t.copy(
                sourceTrackId = newFingerprint ?: t.sourceTrackId, uri = f.uri, sizeBytes = f.sizeBytes, fileMtime = f.modifiedMs,
                title = title(meta, f), artist = meta.artist.orEmpty().trim(), album = meta.album.orEmpty().trim(),
                durationMs = meta.durationMs, trackNumber = meta.trackNumber, releaseYear = meta.year,
                searchText = searchText(meta, f),
                // El archivo está y ha cambiado: se da otra oportunidad a pistas marcadas por error de reproducción.
                available = true, unavailableReason = null, missingSince = null, playFailCount = 0, lastIndexedAt = now,
            ),
        )
    }

    private suspend fun create(a: Action.New, now: Long): Long {
        val m = a.meta
        val id = db.tracks().insert(
            Track(
                source = SOURCE, sourceTrackId = a.fingerprint, uri = a.file.uri, title = title(m, a.file),
                artist = m.artist.orEmpty().trim(), album = m.album.orEmpty().trim(), durationMs = m.durationMs,
                trackNumber = m.trackNumber, releaseYear = m.year, searchText = searchText(m, a.file),
                sizeBytes = a.file.sizeBytes, fileMtime = a.file.modifiedMs, lastIndexedAt = now, createdAt = now,
            ),
        )
        // Etiquetas del archivo: solo al dar de alta la pista (no se vuelven a crear si el administrador las quita).
        m.year?.takeIf { it in 1900..2100 }?.let { y -> db.tags().assign(id, tags.getOrCreate("DECADE", "${y / 10 * 10}s").id, now, "IMPORT") }
        m.genre.orEmpty().split(';', '/').map { it.trim() }
            .filter { it.isNotEmpty() && !it.matches(Regex("^\\(?\\d+\\)?$")) }.take(3)
            .forEach { g -> db.tags().assign(id, tags.getOrCreate("GENRE", g).id, now, "IMPORT") }
        return id
    }

    private fun title(m: AudioMetadata, f: LibraryFile) = m.title?.trim()?.takeIf { it.isNotEmpty() } ?: f.name.substringBeforeLast('.')
    private fun searchText(m: AudioMetadata, f: LibraryFile) =
        Text.normalize("${title(m, f)} ${m.artist.orEmpty()} ${m.album.orEmpty()}")

    private fun publish() {
        events.publish(Event("library.scan.updated", Json.encodeToJsonElement(ScanProgress.serializer(), _progress.value) as JsonObject, adminOnly = true))
    }

    private fun summary(p: ScanProgress) =
        "state:${p.state}, added:${p.added}, updated:${p.updated}, moved:${p.moved}, missing:${p.missing}, duplicates:${p.duplicates}, errors:${p.errors}"

    companion object {
        const val SOURCE = "LOCAL"
        private const val BATCH = 100
        private const val CHUNK = 500
    }
}
