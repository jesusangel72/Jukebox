package app.jukebox.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

/** Fila mínima de una pista local para el reindexado (evita cargar la entidad completa de 50 000 pistas). */
data class LocalTrackRow(
    val id: Long,
    val sourceTrackId: String,
    val uri: String?,
    val sizeBytes: Long,
    val fileMtime: Long,
    val available: Boolean,
    val unavailableReason: String?,
)

data class TagWithCount(
    val id: Long,
    val name: String,
    val normalizedName: String,
    val category: String,
    val description: String?,
    val color: String?,
    val icon: String?,
    val active: Boolean,
    val mergedIntoId: Long?,
    val trackCount: Int,
)

data class CatalogTagCount(
    val id: Long,
    val name: String,
    val category: String,
    val color: String?,
    val icon: String?,
    val trackCount: Int,
)

data class TrackTagRow(
    val trackId: Long,
    val tagId: Long,
    val name: String,
    val category: String,
    val color: String?,
    val icon: String?,
    val active: Boolean,
    val assignmentSource: String,
)

/** `searchText` sin apóstrofos, para que «dont» encuentre «don't» (la consulta los quita en `Text.searchTerms`). */
internal const val SEARCH_TEXT = "replace(replace(t.searchText, '''', ''), '’', '')"

/**
 * Filtro común de búsqueda de pistas (parámetros fijos: Room KMP no admite SQL dinámico cómodo).
 * - `q1..q4`: términos ya normalizados y con `%`/`_`/`\` escapados; '' = sin filtro.
 * - Etiquetas: dentro de una categoría basta con una (OR); entre categorías se exigen todas (AND).
 *   Se cumple si el nº de categorías distintas cubiertas por `tagIds` es igual a `categoryCount`.
 */
internal const val FILTER = """
    (:q1 = '' OR $SEARCH_TEXT LIKE '%' || :q1 || '%' ESCAPE '\')
    AND (:q2 = '' OR $SEARCH_TEXT LIKE '%' || :q2 || '%' ESCAPE '\')
    AND (:q3 = '' OR $SEARCH_TEXT LIKE '%' || :q3 || '%' ESCAPE '\')
    AND (:q4 = '' OR $SEARCH_TEXT LIKE '%' || :q4 || '%' ESCAPE '\')
    AND (:available IS NULL OR t.available = :available)
    AND (:blocked IS NULL OR t.blocked = :blocked)
    AND (:categoryCount = 0 OR t.id IN (
        SELECT x.trackId FROM track_tag x JOIN tag g ON g.id = x.tagId
        WHERE x.tagId IN (:tagIds) GROUP BY x.trackId HAVING COUNT(DISTINCT g.category) = :categoryCount))
"""

@Dao
interface TrackDao {
    @Insert
    suspend fun insert(track: Track): Long

    @Update
    suspend fun update(track: Track)

    @Query("SELECT * FROM track WHERE id = :id")
    suspend fun get(id: Long): Track?

    @Query("SELECT * FROM track WHERE id IN (:ids)")
    suspend fun getAll(ids: List<Long>): List<Track>

    @Query("SELECT id, sourceTrackId, uri, sizeBytes, fileMtime, available, unavailableReason FROM track WHERE source = :source")
    suspend fun localRows(source: String): List<LocalTrackRow>

    @Query("UPDATE track SET available = 0, unavailableReason = 'FILE_MISSING', missingSince = :now WHERE id IN (:ids)")
    suspend fun markMissing(ids: List<Long>, now: Long)

    @Query("UPDATE track SET available = 1, unavailableReason = NULL, missingSince = NULL, lastIndexedAt = :now WHERE id IN (:ids)")
    suspend fun markPresent(ids: List<Long>, now: Long)

    @Query("DELETE FROM track WHERE id = :id")
    suspend fun delete(id: Long)

    /** Borrado definitivo del catálogo (petición del administrador). Etiquetas, catálogos de sesión y excepciones caen en cascada. */
    @Query("DELETE FROM track WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<Long>)

    @Query(
        "SELECT t.* FROM track t WHERE $FILTER " +
            "ORDER BY lower(t.artist), lower(t.title), t.id LIMIT :limit OFFSET :offset",
    )
    suspend fun search(
        q1: String, q2: String, q3: String, q4: String,
        available: Int?, blocked: Int?, tagIds: List<Long>, categoryCount: Int,
        limit: Int, offset: Int,
    ): List<Track>

    @Query("SELECT COUNT(*) FROM track t WHERE $FILTER")
    suspend fun searchCount(
        q1: String, q2: String, q3: String, q4: String,
        available: Int?, blocked: Int?, tagIds: List<Long>, categoryCount: Int,
    ): Int

    @Query("SELECT t.id FROM track t WHERE $FILTER ORDER BY t.id LIMIT :limit")
    suspend fun searchIds(
        q1: String, q2: String, q3: String, q4: String,
        available: Int?, blocked: Int?, tagIds: List<Long>, categoryCount: Int,
        limit: Int,
    ): List<Long>

    @Query("SELECT * FROM track WHERE available = 0 AND unavailableReason = 'FILE_MISSING' ORDER BY missingSince DESC, id LIMIT :limit")
    suspend fun missing(limit: Int): List<Track>

    @Query(
        "SELECT * FROM track WHERE available = 1 AND id != :excludeId AND searchText = :searchText " +
            "AND ABS(durationMs - :durationMs) <= 1000 ORDER BY id",
    )
    suspend fun relinkCandidates(excludeId: Long, searchText: String, durationMs: Long): List<Track>

    @Query(
        "SELECT t.* FROM track t WHERE t.available = 1 AND t.blocked = 0 " +
            "AND t.id IN (SELECT trackId FROM session_track WHERE musicSessionId = :sessionId) AND $FILTER " +
            "ORDER BY lower(t.artist), lower(t.title), t.id LIMIT :limit OFFSET :offset",
    )
    suspend fun searchCatalog(
        sessionId: Long, q1: String, q2: String, q3: String, q4: String,
        available: Int?, blocked: Int?, tagIds: List<Long>, categoryCount: Int,
        limit: Int, offset: Int,
    ): List<Track>

    @Query(
        "SELECT COUNT(*) FROM track t WHERE t.available = 1 AND t.blocked = 0 " +
            "AND t.id IN (SELECT trackId FROM session_track WHERE musicSessionId = :sessionId) AND $FILTER",
    )
    suspend fun searchCatalogCount(
        sessionId: Long, q1: String, q2: String, q3: String, q4: String,
        available: Int?, blocked: Int?, tagIds: List<Long>, categoryCount: Int,
    ): Int

    /** Candidatas de autorrelleno: reproducibles de la sesión, las menos recientes primero (nunca sonadas antes). */
    @Query(
        "SELECT t.* FROM track t JOIN session_track s ON s.trackId = t.id " +
            "WHERE s.musicSessionId = :sessionId AND t.available = 1 AND t.blocked = 0 " +
            "ORDER BY (t.lastPlayedAt IS NOT NULL), t.lastPlayedAt, t.id LIMIT :limit",
    )
    suspend fun autofillCandidates(sessionId: Long, limit: Int): List<Track>

    @Query("UPDATE track SET lastPlayedAt = :now WHERE id = :id")
    suspend fun markPlayed(id: Long, now: Long)

    @Query("UPDATE track SET playFailCount = 0 WHERE id = :id")
    suspend fun resetFailures(id: Long)

    @Query("UPDATE track SET playFailCount = playFailCount + 1 WHERE id = :id")
    suspend fun addFailure(id: Long)

    @Query("UPDATE track SET available = 0, unavailableReason = :reason WHERE id = :id")
    suspend fun markUnplayable(id: Long, reason: String)

    @Query("SELECT COUNT(*) FROM track")
    suspend fun count(): Int

    /** Etiquetas activas con el nº de pistas votables de la sesión que las llevan (solo las que tienen alguna). */
    @Query(
        "SELECT g.id, g.name, g.category, g.color, g.icon, COUNT(*) AS trackCount FROM tag g " +
            "JOIN track_tag x ON x.tagId = g.id " +
            "JOIN session_track s ON s.trackId = x.trackId AND s.musicSessionId = :sessionId " +
            "JOIN track t ON t.id = x.trackId AND t.available = 1 AND t.blocked = 0 " +
            "WHERE g.active = 1 GROUP BY g.id ORDER BY g.category, lower(g.name)",
    )
    suspend fun catalogTagCounts(sessionId: Long): List<CatalogTagCount>

    @Query("SELECT COUNT(*) FROM track WHERE available = 1")
    suspend fun countAvailable(): Int

    @Query("SELECT COUNT(*) FROM track WHERE available = 0")
    suspend fun countUnavailable(): Int
}

@Dao
interface TagDao {
    @Insert
    suspend fun insert(tag: Tag): Long

    @Update
    suspend fun update(tag: Tag)

    @Query("SELECT * FROM tag WHERE id = :id")
    suspend fun get(id: Long): Tag?

    @Query("SELECT * FROM tag WHERE id IN (:ids)")
    suspend fun getAll(ids: List<Long>): List<Tag>

    @Query("SELECT * FROM tag WHERE category = :category AND normalizedName = :normalizedName")
    suspend fun find(category: String, normalizedName: String): Tag?

    @Query("SELECT COUNT(*) FROM tag")
    suspend fun count(): Int

    @Query(
        "SELECT g.*, (SELECT COUNT(*) FROM track_tag x WHERE x.tagId = g.id) AS trackCount " +
            "FROM tag g WHERE g.mergedIntoId IS NULL ORDER BY g.category, lower(g.name)",
    )
    suspend fun allWithCounts(): List<TagWithCount>

    // --- asignaciones ---

    /** Asigna como MANUAL; si ya existía (p. ej. INFERRED) pasa a MANUAL. */
    @Query(
        "INSERT INTO track_tag(trackId, tagId, assignedAt, assignmentSource) VALUES(:trackId, :tagId, :now, :source) " +
            "ON CONFLICT(trackId, tagId) DO UPDATE SET assignmentSource = CASE " +
            "WHEN track_tag.assignmentSource = 'MANUAL' OR excluded.assignmentSource = 'MANUAL' THEN 'MANUAL' " +
            "ELSE excluded.assignmentSource END",
    )
    suspend fun assign(trackId: Long, tagId: Long, now: Long, source: String)

    @Query("DELETE FROM track_tag WHERE trackId IN (:trackIds) AND tagId IN (:tagIds)")
    suspend fun unassign(trackIds: List<Long>, tagIds: List<Long>)

    @Query(
        "SELECT x.trackId, g.id AS tagId, g.name, g.category, g.color, g.icon, g.active, x.assignmentSource " +
            "FROM track_tag x JOIN tag g ON g.id = x.tagId WHERE x.trackId IN (:trackIds) ORDER BY g.category, lower(g.name)",
    )
    suspend fun forTracks(trackIds: List<Long>): List<TrackTagRow>

    /** Mueve todas las asignaciones de [from] a [into]; MANUAL prevalece sobre otras fuentes. */
    @Query(
        "INSERT INTO track_tag(trackId, tagId, assignedAt, assignmentSource) " +
            "SELECT trackId, :into, assignedAt, assignmentSource FROM track_tag WHERE tagId = :from AND 1 " +
            "ON CONFLICT(trackId, tagId) DO UPDATE SET assignmentSource = CASE " +
            "WHEN track_tag.assignmentSource = 'MANUAL' OR excluded.assignmentSource = 'MANUAL' THEN 'MANUAL' " +
            "ELSE track_tag.assignmentSource END",
    )
    suspend fun copyAssignments(from: Long, into: Long)

    @Query("DELETE FROM track_tag WHERE tagId = :tagId")
    suspend fun clearAssignments(tagId: Long)

    /** Pasa las asignaciones de la pista [from] a la [into] (relink); MANUAL prevalece. */
    @Query(
        "INSERT INTO track_tag(trackId, tagId, assignedAt, assignmentSource) " +
            "SELECT :into, tagId, assignedAt, assignmentSource FROM track_tag WHERE trackId = :from AND 1 " +
            "ON CONFLICT(trackId, tagId) DO UPDATE SET assignmentSource = CASE " +
            "WHEN track_tag.assignmentSource = 'MANUAL' OR excluded.assignmentSource = 'MANUAL' THEN 'MANUAL' " +
            "ELSE track_tag.assignmentSource END",
    )
    suspend fun copyTrackAssignments(from: Long, into: Long)
}
