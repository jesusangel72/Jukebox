package app.jukebox.library

import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.metadata.MetadataFinder
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.Track
import app.jukebox.queue.QueueService
import app.jukebox.tags.TagService
import app.jukebox.time.Clock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
data class TrackQuery(
    val q: String = "",
    val tagIds: List<Long> = emptyList(),
    val available: Boolean? = null,
    val blocked: Boolean? = null,
)

@Serializable
data class PatchTrack(
    val releaseYearManual: Int? = null,
    val clearReleaseYear: Boolean = false,
    val blocked: Boolean? = null,
    val blockReason: String? = null,
    /** Título nuevo en la base de datos. */
    val title: String? = null,
    /** Si viene con `title`, renombra también el archivo en la carpeta de música. */
    val renameFile: Boolean = false,
)

/** Selección de pistas para una operación en lote: lista explícita o “todo lo que cumple este filtro”. */
@Serializable
data class BatchTagRequest(
    val trackIds: List<Long>? = null,
    val filter: TrackQuery? = null,
    val add: List<Long> = emptyList(),
    val remove: List<Long> = emptyList(),
)

@Serializable
data class DeleteFilesRequest(
    val trackIds: List<Long> = emptyList(),
    /** Además de borrar los archivos, elimina las pistas de la base de datos (etiquetas, votos e historial incluidos). */
    val alsoDeleteFromDatabase: Boolean = false,
)

/** Resultado de borrar archivos: cuántos se borraron, cuántos ya no estaban y cuántos no se pudieron borrar. Con [DeleteFilesRequest.alsoDeleteFromDatabase], cuántas pistas se quitaron de la base de datos (`dbDeleted`) y cuántas se dejaron intactas por estar sonando o reservadas (`playing`). */
@Serializable
data class DeletedFiles(val deleted: Int, val absent: Int, val failed: Int, val dbDeleted: Int = 0, val playing: Int = 0)

/** Resultado de borrar de la base de datos pistas desaparecidas. `playing` = dejadas intactas por estar activas en la cola. */
@Serializable
data class DeletedFromDatabase(val deleted: Int, val playing: Int = 0)

/** Resultado de buscar los metadatos de una pista fuera del teléfono. [tagsAdded] = etiquetas de género y década que se han añadido. */
@Serializable
data class MetadataResult(
    val found: Boolean,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val tagsAdded: List<String> = emptyList(),
    val track: TrackDto,
)

/** Progreso de la búsqueda de metadatos en lote (en segundo plano, una pista cada [TrackService.METADATA_PACE_MS]). */
@Serializable
data class MetadataBatchProgress(
    val state: String = "IDLE", // IDLE | RUNNING | DONE
    val total: Int = 0,
    val processed: Int = 0,
    val tagged: Int = 0,
    val notFound: Int = 0,
    val errors: Int = 0,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
)

class TrackService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val queue: QueueService,
    private val tags: TagService,
    private val metadataFinder: MetadataFinder? = null,
    private val source: () -> LibrarySource?,
    private val isScanning: () -> Boolean,
) {
    private val metadataBatchRunning = AtomicBoolean(false)
    private val _metadataBatch = MutableStateFlow(MetadataBatchProgress())

    /** Estado de la última búsqueda de metadatos en lote (la página lo consulta mientras está RUNNING). */
    val metadataBatch: StateFlow<MetadataBatchProgress> = _metadataBatch

    suspend fun search(query: TrackQuery, page: Int, pageSize: Int): Page<TrackDto> {
        val f = Filter.of(query, db)
        val total = db.tracks().searchCount(f.q[0], f.q[1], f.q[2], f.q[3], f.available, f.blocked, f.tagIds, f.categoryCount)
        val rows = db.tracks().search(f.q[0], f.q[1], f.q[2], f.q[3], f.available, f.blocked, f.tagIds, f.categoryCount, pageSize, page * pageSize)
        return Page(withTags(rows), page, pageSize, total)
    }

    /** Pistas del catálogo votable de una sesión (reproducibles y seleccionadas), con los mismos filtros que la biblioteca. */
    suspend fun searchCatalog(sessionId: Long, query: TrackQuery, page: Int, pageSize: Int): Page<Track> {
        val f = Filter.of(query, db)
        val total = db.tracks().searchCatalogCount(sessionId, f.q[0], f.q[1], f.q[2], f.q[3], null, null, f.tagIds, f.categoryCount)
        val rows = db.tracks().searchCatalog(sessionId, f.q[0], f.q[1], f.q[2], f.q[3], null, null, f.tagIds, f.categoryCount, pageSize, page * pageSize)
        return Page(rows, page, pageSize, total)
    }

    suspend fun get(id: Long): TrackDto = withTags(listOf(db.tracks().get(id) ?: throw ApiError.notFound())).single()

    suspend fun patch(id: Long, req: PatchTrack): TrackDto {
        val current = db.tracks().get(id) ?: throw ApiError.notFound()
        req.releaseYearManual?.let { if (it !in 1900..2100) throw ApiError.validation("Año fuera de rango") }
        req.blockReason?.let { if (it.length > 200) throw ApiError.validation("Motivo demasiado largo") }
        val newTitle = req.title?.trim()?.takeIf { it.isNotEmpty() }
        if (newTitle != null && newTitle.length > 200) throw ApiError.validation("Título demasiado largo")
        // El archivo se renombra fuera de la transacción: si falla no se toca la base de datos; si la base de datos
        // fallara después, el escaneo repararía la uri por la huella del contenido (docs/architecture.md).
        val renamed = if (newTitle != null && newTitle != current.title && req.renameFile) renameFileOnDisk(current, newTitle) else null
        return writer.write {
            var updated = current
            if (req.clearReleaseYear) updated = updated.copy(releaseYearManual = null)
            else if (req.releaseYearManual != null) updated = updated.copy(releaseYearManual = req.releaseYearManual)
            if (req.blocked != null) {
                updated = updated.copy(blocked = req.blocked, blockReason = if (req.blocked) req.blockReason else null)
            }
            if (newTitle != null && newTitle != current.title) {
                updated = updated.copy(title = newTitle, searchText = Text.normalize("$newTitle ${current.artist} ${current.album}"), uri = renamed?.uri ?: updated.uri)
            }
            if (updated != current) {
                db.tracks().update(updated)
                if (updated.blocked && !current.blocked) queue.onTracksUnplayable(this, listOf(id), "TRACK_BLOCKED")
                audit.record("admin", "TRACK_UPDATED", "track:$id", describeChange(current, updated) + if (renamed != null) ", file:${renamed.name}" else "")
                emit("library.updated", adminOnly = true)
            }
            updated
        }.let { get(id) }
    }

    /**
     * Renombra el archivo de [t] sustituyendo su título dentro del nombre (`01 - Artista - Viejo.mp3` → `01 - Artista - Nuevo.mp3`);
     * si el título no aparece en el nombre, el archivo pasa a llamarse como el título nuevo. Se conserva la extensión.
     */
    private suspend fun renameFileOnDisk(t: Track, newTitle: String): LibraryFile {
        val src = source() ?: throw ApiError.conflict("NO_LIBRARY_SOURCE", "No hay carpeta de música configurada en el anfitrión")
        if (isScanning()) throw ApiError.conflict("SCAN_IN_PROGRESS", "Hay un escaneo en curso")
        val uri = t.uri ?: throw ApiError.conflict("FILE_MISSING", "La pista no tiene archivo que renombrar")
        // Nombre y extensión actuales deducidos de la uri (file:// y fake:// dan el path; content:// suele traer el nombre al final).
        val old = runCatching { java.net.URI(uri).path?.substringAfterLast('/') }.getOrNull()
        val ext = old?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isLetterOrDigit) }
        val oldBase = if (ext != null && old!!.endsWith(".$ext")) old.removeSuffix(".$ext") else old
        // Solo la primera aparición del título: un título corto (p. ej. «A» en «ABBA - ...») no debe destrozar el nombre.
        val newBase = if (oldBase != null && oldBase.contains(t.title, ignoreCase = true)) Regex(Regex.escape(t.title), RegexOption.IGNORE_CASE).replaceFirst(oldBase, newTitle) else newTitle
        val name = sanitizeFileName(if (ext != null) "$newBase.$ext" else newBase)
        return try {
            src.rename(LibraryFile(uri, old ?: t.title, t.sizeBytes, t.fileMtime), name)
        } catch (e: IOException) {
            throw ApiError.conflict("RENAME_FAILED", "No se pudo renombrar el archivo: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), " ").replace(Regex("\\s+"), " ").trim().trimEnd('.')
            .take(200).ifEmpty { "pista" }

    /**
     * Busca los metadatos de la pista en MusicBrainz (a petición del administrador) y le pone la etiqueta de década
     * (año de primera publicación) y hasta [MAX_GENRES] de género, como INFERRED. Sustituye las de una búsqueda
     * anterior (que pueden ser de un año equivocado); las del archivo (IMPORT) y las manuales no se tocan.
     */
    suspend fun lookupMetadata(id: Long): MetadataResult {
        val finder = metadataFinder ?: throw ApiError.conflict("METADATA_LOOKUP_DISABLED", "La búsqueda de metadatos en Internet no está disponible")
        val current = db.tracks().get(id) ?: throw ApiError.notFound()
        return applyMetadata(current, finder)
    }

    /** Una pista: busca y etiqueta. `null` en [MetadataResult.found] = MusicBrainz no la conoce. */
    private suspend fun applyMetadata(track: Track, finder: MetadataFinder): MetadataResult {
        val id = track.id
        val found = try {
            finder.find(track.artist, track.title, track.album)
        } catch (e: IOException) {
            throw ApiError("METADATA_LOOKUP_FAILED", 502, "No se pudo consultar Internet: ${e.message ?: e.javaClass.simpleName}")
        } ?: return MetadataResult(found = false, track = get(id))
        val added = writer.write {
            val now = clock.nowMs()
            // Repetir la búsqueda corrige lo que puso otra: solo se conservan la década y el género del archivo o del
            // administrador (no INFERRED).
            val current = db.tags().forTracks(listOf(id))
            val previous = current.filter { it.assignmentSource == "INFERRED" && (it.category == "DECADE" || it.category == "GENRE") }
            val keepDecade = current.any { it.category == "DECADE" && it.assignmentSource != "INFERRED" }
            val keepGenres = current.any { it.category == "GENRE" && it.assignmentSource != "INFERRED" }
            val toAssign = buildList {
                if (!keepDecade) found.year?.takeIf { it in 1900..2100 }?.let { add(tags.getOrCreate("DECADE", "${it / 10 * 10}s")) }
                if (!keepGenres) found.genres.take(MAX_GENRES).forEach { add(tags.getOrCreate("GENRE", it)) }
            }.distinctBy { it.id }
            val assigned = toAssign.map { it.id }.toSet()
            db.tags().unassign(listOf(id), previous.map { it.tagId }.filterNot { it in assigned })
            toAssign.forEach { db.tags().assign(id, it.id, now, "INFERRED") }
            audit.record("admin", "TRACK_METADATA_FETCHED", "track:$id", "${found.artist} — ${found.title}, year:${found.year}, genres:${found.genres}, tags:${toAssign.map { it.name }}")
            emit("library.updated", adminOnly = true)
            toAssign.map { it.name }
        }
        return MetadataResult(found = true, year = found.year, genres = found.genres, tagsAdded = added, track = get(id))
    }

    /**
     * Prepara una búsqueda de metadatos en lote: valida la selección, reserva el turno (solo una a la vez) y devuelve
     * los ids. El llamador lanza [runMetadataBatch] en segundo plano y consulta [metadataBatch].
     */
    suspend fun startMetadataBatch(req: BatchTagRequest): List<Long> {
        if (metadataFinder == null) throw ApiError.conflict("METADATA_LOOKUP_DISABLED", "La búsqueda de metadatos en Internet no está disponible")
        val ids = selection(req)
        if (ids.size > MAX_METADATA_BATCH) throw ApiError.validation("Máximo $MAX_METADATA_BATCH pistas por búsqueda")
        if (!metadataBatchRunning.compareAndSet(false, true)) throw ApiError.conflict("METADATA_BATCH_IN_PROGRESS", "Ya hay una búsqueda de metadatos en curso")
        _metadataBatch.value = MetadataBatchProgress(state = "RUNNING", total = ids.size, startedAt = clock.nowMs())
        return ids
    }

    /**
     * Ejecuta el lote en serie: espera a que termine cada pista (y su pausa) antes de empezar la siguiente, para no
     * superar el límite de MusicBrainz (1 consulta/s). Los fallos de red se cuentan y se sigue con el resto.
     */
    suspend fun runMetadataBatch(ids: List<Long>) {
        val finder = metadataFinder
        var processed = 0
        var tagged = 0
        var notFound = 0
        var errors = 0
        try {
            for ((i, id) in ids.withIndex()) {
                val track = db.tracks().get(id)
                val result = if (track == null || finder == null) null else try {
                    applyMetadata(track, finder)
                } catch (e: IOException) {
                    null
                } catch (e: ApiError) {
                    null
                }
                if (result?.found == true) tagged++ else if (result == null) errors++ else notFound++
                processed++
                _metadataBatch.value = _metadataBatch.value.copy(processed = processed, tagged = tagged, notFound = notFound, errors = errors)
                if (i < ids.lastIndex) delay(METADATA_PACE_MS)
            }
        } finally {
            metadataBatchRunning.set(false)
            _metadataBatch.value = _metadataBatch.value.copy(
                state = "DONE", processed = processed, tagged = tagged, notFound = notFound, errors = errors, finishedAt = clock.nowMs(),
            )
        }
    }

    /** Ids de la selección: lista explícita o todo lo que cumple el filtro (máx. [MAX_BATCH]). */
    private suspend fun selection(req: BatchTagRequest): List<Long> {
        if (req.trackIds == null && req.filter == null) throw ApiError.validation("Indica trackIds o filter")
        val ids = (req.trackIds ?: Filter.of(req.filter!!, db).let { f ->
            db.tracks().searchIds(f.q[0], f.q[1], f.q[2], f.q[3], f.available, f.blocked, f.tagIds, f.categoryCount, MAX_BATCH + 1)
        }).distinct()
        if (ids.size > MAX_BATCH) throw ApiError.validation("Máximo $MAX_BATCH pistas por operación")
        return ids
    }

    /** Añade/retira etiquetas a muchas pistas en una transacción. Devuelve el nº de pistas afectadas. */
    suspend fun batchTags(req: BatchTagRequest): Int {
        if (req.add.isEmpty() && req.remove.isEmpty()) throw ApiError.validation("Indica etiquetas que añadir o retirar")
        if (req.add.intersect(req.remove.toSet()).isNotEmpty()) throw ApiError.validation("Una etiqueta no puede estar en add y remove")
        val ids = selection(req)
        return writer.write {
            val toAdd = db.tags().getAll(req.add)
            if (toAdd.size != req.add.toSet().size) throw ApiError.validation("Etiqueta inexistente en add")
            toAdd.firstOrNull { !it.active }?.let { throw ApiError.validation("«${it.name}» está desactivada") }
            if (db.tags().getAll(req.remove).size != req.remove.toSet().size) throw ApiError.validation("Etiqueta inexistente en remove")
            val existing = ids.chunked(CHUNK).flatMap { db.tracks().getAll(it) }.map { it.id }
            if (existing.size != ids.toSet().size) throw ApiError.validation("Alguna pista no existe")
            val now = clock.nowMs()
            for (trackId in existing) for (tag in toAdd) db.tags().assign(trackId, tag.id, now, "MANUAL")
            if (req.remove.isNotEmpty()) existing.chunked(CHUNK).forEach { db.tags().unassign(it, req.remove) }
            audit.record("admin", "TRACKS_TAGGED", details = "tracks:${existing.size}, add:${req.add}, remove:${req.remove}")
            emit("library.updated", adminOnly = true)
            existing.size
        }
    }

    /**
     * Borra los archivos de las pistas indicadas en el almacenamiento (petición del administrador para liberar memoria).
     * Con [DeleteFilesRequest.alsoDeleteFromDatabase], además elimina las pistas de la base de datos con sus etiquetas,
     * votos e historial (cascada). Sin ella, las pistas quedan «desaparecidas» (FILE_MISSING) conservando etiquetas e
     * historial, igual que cuando un archivo desaparece por fuera del sistema.
     * Las pistas sonando o reservadas no se tocan (ni archivos ni base de datos): se informa de cuántas eran.
     * Falla antes de tocar nada si alguna pista no existe.
     */
    suspend fun deleteFiles(req: DeleteFilesRequest): DeletedFiles {
        if (req.trackIds.isEmpty()) throw ApiError.validation("Indica pistas para borrar")
        if (isScanning()) throw ApiError.conflict("SCAN_IN_PROGRESS", "Hay un escaneo en curso")
        val src = source() ?: throw ApiError.conflict("NO_LIBRARY_SOURCE", "No hay carpeta de música configurada en el anfitrión")
        val ids = req.trackIds.distinct()
        if (ids.size > MAX_BATCH) throw ApiError.validation("Máximo $MAX_BATCH pistas por operación")
        val tracks = ids.chunked(CHUNK).flatMap { db.tracks().getAll(it) }
        if (tracks.size != ids.size) throw ApiError.validation("Alguna pista no existe")
        val busy = if (req.alsoDeleteFromDatabase) db.queue().inFlight().map { it.trackId }.toSet() else emptySet()
        var deleted = 0
        var absent = 0
        var failed = 0
        val gone = ArrayList<Long>(tracks.size)
        for (t in tracks) {
            if (t.id in busy) continue // está sonando o reservada: borrarla ahora rompería la reproducción en marcha
            val uri = t.uri
            if (uri == null) { absent++; gone += t.id; continue }
            try {
                if (src.delete(LibraryFile(uri, t.title, t.sizeBytes, t.fileMtime))) deleted++ else absent++
                gone += t.id
            } catch (e: IOException) { failed++ } // sin permiso, carpeta retirada…: se sigue con el resto y se informa
        }
        if (gone.isNotEmpty()) writer.write {
            queue.onTracksUnplayable(this, gone, "TRACK_DELETED") // anula votos activos con reembolso y cancela la reserva
            if (req.alsoDeleteFromDatabase) {
                // Orden FK: votos y cola (sin borrado en cascada) antes que la pista; el resto cae en cascada.
                gone.chunked(CHUNK).forEach {
                    db.votes().deleteHistoryForTracks(it)
                    db.queue().deleteForTracks(it)
                    db.tracks().deleteAll(it)
                }
            } else {
                gone.chunked(CHUNK).forEach { db.tracks().markMissing(it, clock.nowMs()) }
            }
            audit.record("admin", if (req.alsoDeleteFromDatabase) "TRACKS_DELETED" else "TRACK_FILES_DELETED", details = "deleted:$deleted, absent:$absent, failed:$failed, tracks:${gone.size}")
            emit("library.updated", adminOnly = true)
        }
        return DeletedFiles(deleted, absent, failed, if (req.alsoDeleteFromDatabase) gone.size else 0, busy.size)
    }

    /**
     * Elimina del catálogo las pistas desaparecidas (FILE_MISSING) cuyos archivos ya no están: se pierden sus etiquetas,
     * votos e historial. No toca el almacenamiento (funciona sin carpeta configurada o con la tarjeta retirada) y
     * rechaza pistas disponibles: si su archivo sigue en la carpeta, el escaneo las volvería a crear.
     */
    suspend fun deleteFromDatabase(req: DeleteFilesRequest): DeletedFromDatabase {
        if (req.trackIds.isEmpty()) throw ApiError.validation("Indica pistas para borrar")
        if (isScanning()) throw ApiError.conflict("SCAN_IN_PROGRESS", "Hay un escaneo en curso")
        val ids = req.trackIds.distinct()
        if (ids.size > MAX_BATCH) throw ApiError.validation("Máximo $MAX_BATCH pistas por operación")
        val tracks = ids.chunked(CHUNK).flatMap { db.tracks().getAll(it) }
        if (tracks.size != ids.size) throw ApiError.validation("Alguna pista no existe")
        tracks.firstOrNull { it.available || it.unavailableReason != "FILE_MISSING" }
            ?.let { throw ApiError.validation("«${it.title}» no está desaparecida: esto solo borra pistas sin archivo (usa «Borrar archivos» para el resto)") }
        val busy = db.queue().inFlight().map { it.trackId }.toSet()
        val gone = tracks.map { it.id }.filter { it !in busy }
        if (gone.isNotEmpty()) writer.write {
            queue.onTracksUnplayable(this, gone, "TRACK_DELETED") // anula votos activos con reembolso y cancela la reserva
            gone.chunked(CHUNK).forEach {
                db.votes().deleteHistoryForTracks(it)
                db.queue().deleteForTracks(it)
                db.tracks().deleteAll(it)
            }
            audit.record("admin", "TRACKS_DELETED", details = "dbDeleted:${gone.size}, playing:${busy.size}")
            emit("library.updated", adminOnly = true)
        }
        return DeletedFromDatabase(gone.size, busy.size)
    }

    /** Pistas desaparecidas con candidatos de reparación (misma identidad lógica, archivo nuevo). */
    suspend fun missingWithCandidates(limit: Int = 200): List<RelinkCandidates> {
        val missing = db.tracks().missing(limit)
        return missing.map { m ->
            val candidates = db.tracks().relinkCandidates(m.id, m.searchText, m.durationMs)
            val dtos = withTags(listOf(m) + candidates)
            RelinkCandidates(dtos.first(), dtos.drop(1))
        }
    }

    /**
     * Repara la referencia de una pista desaparecida [oldId] con el archivo de [newId] (pista creada por el escaneo).
     * Se conserva la identidad antigua (id, etiquetas, historial); la nueva fila desaparece.
     * Las referencias de votos, cola, catálogos de sesión y excepciones de temática que apuntaban a la fila nueva pasan a la antigua.
     */
    suspend fun relink(oldId: Long, newId: Long) {
        if (isScanning()) throw ApiError.conflict("SCAN_IN_PROGRESS", "Hay un escaneo en curso")
        writer.write {
            val old = db.tracks().get(oldId) ?: throw ApiError.notFound()
            val new = db.tracks().get(newId) ?: throw ApiError.notFound()
            if (old.available || old.unavailableReason != "FILE_MISSING") throw ApiError.conflict("NOT_MISSING", "La pista original no está desaparecida")
            if (!new.available || old.source != new.source || oldId == newId) throw ApiError.validation("Candidato no válido")
            db.tags().copyTrackAssignments(newId, oldId)
            db.votes().repointVotes(newId, oldId)
            db.votes().repointActive(newId, oldId)
            db.queue().repointTrack(newId, oldId)
            db.sessions().repointTracks(newId, oldId)
            db.themes().repointOverrides(newId, oldId)
            db.tracks().delete(newId) // libera el índice único (source, sourceTrackId); sus etiquetas caen en cascada
            db.tracks().update(
                old.copy(
                    sourceTrackId = new.sourceTrackId, uri = new.uri, sizeBytes = new.sizeBytes, fileMtime = new.fileMtime,
                    title = new.title, artist = new.artist, album = new.album, durationMs = new.durationMs,
                    trackNumber = new.trackNumber, releaseYear = new.releaseYear, searchText = new.searchText,
                    available = true, unavailableReason = null, missingSince = null, lastIndexedAt = clock.nowMs(),
                ),
            )
            audit.record("admin", "TRACK_RELINKED", "track:$oldId", "from:$newId")
            emit("library.updated", adminOnly = true)
        }
    }

    private suspend fun withTags(rows: List<Track>): List<TrackDto> {
        if (rows.isEmpty()) return emptyList()
        val byTrack = db.tags().forTracks(rows.map { it.id }).groupBy { it.trackId }
        return rows.map { it.toDto(byTrack[it.id].orEmpty()) }
    }

    private fun describeChange(a: Track, b: Track) = buildList {
        if (a.title != b.title) add("title:${b.title}")
        if (a.releaseYearManual != b.releaseYearManual) add("year:${b.releaseYearManual}")
        if (a.blocked != b.blocked) add("blocked:${b.blocked}")
    }.joinToString()

    /** Parámetros de búsqueda normalizados para el DAO. */
    private class Filter(val q: List<String>, val available: Int?, val blocked: Int?, val tagIds: List<Long>, val categoryCount: Int) {
        companion object {
            suspend fun of(query: TrackQuery, db: AppDatabase): Filter {
                val tags = if (query.tagIds.isEmpty()) emptyList() else db.tags().getAll(query.tagIds.distinct())
                if (tags.size != query.tagIds.distinct().size) throw ApiError.validation("Etiqueta inexistente en el filtro")
                return Filter(
                    Text.searchTerms(query.q), query.available?.let { if (it) 1 else 0 }, query.blocked?.let { if (it) 1 else 0 },
                    tags.map { it.id }, tags.map { it.category }.distinct().size,
                )
            }
        }
    }

    private companion object {
        const val MAX_BATCH = 50_000
        const val MAX_GENRES = 3

        /** Tope por búsqueda de metadatos: a 1 consulta/s, 500 pistas ya son ~15 minutos. */
        const val MAX_METADATA_BATCH = 500
        const val METADATA_PACE_MS = 1_000L
        const val CHUNK = 500
    }
}
