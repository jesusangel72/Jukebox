package app.jukebox.themes

import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.library.Page
import app.jukebox.library.Text
import app.jukebox.library.toDto
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.Tag
import app.jukebox.persistence.Theme
import app.jukebox.persistence.ThemeRule
import app.jukebox.persistence.ThemeTrackOverride
import app.jukebox.tags.TagService
import app.jukebox.time.Clock

internal class LoadedTheme(val theme: Theme, val rules: List<ThemeRule>, val overrides: List<ThemeTrackOverride>) {
    val spec = ThemeSpec(
        matchMode = MatchMode.valueOf(theme.matchMode),
        rules = rules.map { r ->
            Rule(
                exclude = r.mode == "EXCLUDE",
                condition = when (r.type) {
                    "TAG" -> Condition.HasTag(r.tagId!!)
                    "YEAR_RANGE" -> Condition.YearRange(r.yearFrom, r.yearTo)
                    else -> Condition.AllLibrary
                },
            )
        },
        overrides = overrides.associate { it.trackId to OverrideAction.valueOf(it.action) },
    )
}

internal suspend fun AppDatabase.loadTheme(id: Long): LoadedTheme {
    val theme = themes().get(id) ?: throw ApiError.notFound()
    return LoadedTheme(theme, themes().rules(id), themes().overrides(id))
}

/** Lee de la base de datos las entradas del motor y lo ejecuta. Es la única vía: la vista previa y la activación usan esto. */
internal suspend fun AppDatabase.evaluate(spec: ThemeSpec): Evaluation {
    val tagIds = spec.rules.mapNotNull { (it.condition as? Condition.HasTag)?.tagId }.distinct()
    val usable = if (tagIds.isEmpty()) emptySet() else tags().getAll(tagIds).filter { it.active && it.mergedIntoId == null }.map { it.id }.toSet()
    val pairs = if (tagIds.isEmpty()) emptyList() else themes().tagPairs(tagIds)
    val tagsByTrack = pairs.groupBy({ it.trackId }, { it.tagId }).mapValues { it.value.toSet() }
    return ThemeEngine.evaluate(spec, themes().trackFacts(), tagsByTrack, usable)
}

/** Advertencias comunes a la vista previa y a “cambios sin aplicar”. */
internal suspend fun AppDatabase.warnings(loaded: LoadedTheme, ev: Evaluation, minCatalogSize: Int): List<Warning> {
    val out = mutableListOf<Warning>()
    val votable = ev.votable.size
    if (votable == 0) out += Warning("CATALOG_EMPTY", "El catálogo está vacío: no se puede activar", blocking = true)
    else if (votable < minCatalogSize) out += Warning("CATALOG_SMALL", "Solo hay $votable canciones votables (se recomiendan al menos $minCatalogSize)")
    val tagNames = tags().getAll(loaded.rules.mapNotNull { it.tagId }.distinct()).associateBy { it.id }
    ev.invalidRules.forEach { i ->
        val tag = tagNames[loaded.rules[i].tagId]
        val why = if (tag == null) "no existe" else if (tag.mergedIntoId != null) "fue fusionada" else "está desactivada"
        out += Warning("INVALID_RULE", "La regla ${i + 1} usa la etiqueta «${tag?.name ?: "?"}», que $why: no coincide con ninguna canción")
    }
    val manualBroken = ev.verdicts.values.count { it.origin == Origin.INCLUDE && (it.discard == Discard.UNAVAILABLE || it.discard == Discard.BLOCKED) }
    if (manualBroken > 0) out += Warning("MANUAL_UNAVAILABLE", "$manualBroken canciones incluidas a mano no se pueden reproducir (archivo desaparecido o bloqueada)")
    return out
}

class ThemeService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
    private val tags: TagService,
    private val sessions: SessionService,
    private val minCatalogSize: () -> Int,
) {
    suspend fun list(): List<ThemeSummary> {
        val rules = db.themes().ruleCounts().associate { it.themeId to it.n }
        val overrides = db.themes().overrideCounts().associate { it.themeId to it.n }
        val activeTheme = db.sessions().active()?.themeId
        return db.themes().all().map {
            val votable = if (it.archived) null else db.evaluate(db.loadTheme(it.id).spec).votable.size
            ThemeSummary(it.id, it.name, it.description, it.matchMode, it.archived, rules[it.id] ?: 0, overrides[it.id] ?: 0, it.id == activeTheme, it.updatedAt, votable)
        }
    }

    suspend fun get(id: Long): ThemeDetail = detail(db.loadTheme(id))

    suspend fun create(req: ThemeRequest): ThemeDetail {
        val id = writer.write {
            val v = validate(req)
            if (db.themes().findByName(v.normalized) != null) throw duplicate(v.name)
            val now = clock.nowMs()
            val id = db.themes().insert(Theme(name = v.name, normalizedName = v.normalized, description = v.description, matchMode = req.matchMode, createdAt = now, updatedAt = now))
            req.rules?.let { storeRules(id, it) }
            audit.record("admin", "THEME_CREATED", "theme:$id", v.name)
            emit("themes.updated", adminOnly = true)
            id
        }
        return get(id)
    }

    suspend fun update(id: Long, req: ThemeRequest): ThemeDetail {
        writer.write {
            val theme = db.themes().get(id) ?: throw ApiError.notFound()
            val v = validate(req)
            db.themes().findByName(v.normalized)?.takeIf { it.id != id }?.let { throw duplicate(v.name) }
            db.themes().update(theme.copy(name = v.name, normalizedName = v.normalized, description = v.description, matchMode = req.matchMode, updatedAt = clock.nowMs()))
            audit.record("admin", "THEME_UPDATED", "theme:$id", v.name)
            emit("themes.updated", adminOnly = true)
        }
        return get(id)
    }

    /** Copia reglas y overrides con un nombre nuevo (la forma de hacer un cambio “efímero” sin tocar la original). */
    suspend fun duplicate(id: Long, name: String?): ThemeDetail {
        val newId = writer.write {
            val src = db.loadTheme(id)
            val base = name?.trim()?.takeIf { it.isNotEmpty() } ?: "${src.theme.name} (copia)"
            if (base.length > MAX_NAME) throw ApiError.validation("El nombre debe tener entre 1 y $MAX_NAME caracteres")
            var candidate = base
            var n = 2
            while (db.themes().findByName(Text.normalize(candidate)) != null) candidate = "$base ${n++}"
            val now = clock.nowMs()
            val copy = db.themes().insert(
                src.theme.copy(id = 0, name = candidate, normalizedName = Text.normalize(candidate), archived = false, createdAt = now, updatedAt = now),
            )
            db.themes().insertRules(src.rules.map { it.copy(id = 0, themeId = copy) })
            db.themes().insertOverrides(src.overrides.map { it.copy(themeId = copy, createdAt = now) })
            audit.record("admin", "THEME_DUPLICATED", "theme:$copy", "from:$id")
            emit("themes.updated", adminOnly = true)
            copy
        }
        return get(newId)
    }

    suspend fun setArchived(id: Long, archived: Boolean): ThemeDetail {
        writer.write {
            val theme = db.themes().get(id) ?: throw ApiError.notFound()
            if (theme.archived != archived) {
                db.themes().update(theme.copy(archived = archived, updatedAt = clock.nowMs()))
                audit.record("admin", if (archived) "THEME_ARCHIVED" else "THEME_UNARCHIVED", "theme:$id")
                emit("themes.updated", adminOnly = true)
            }
        }
        return get(id)
    }

    /** Sustituye todas las reglas. No toca la sesión en marcha: el cambio queda pendiente de aplicar. */
    suspend fun setRules(id: Long, rules: List<RuleDto>): ThemeDetail {
        writer.write {
            val theme = db.themes().get(id) ?: throw ApiError.notFound()
            storeRules(id, rules)
            db.themes().update(theme.copy(updatedAt = clock.nowMs()))
            audit.record("admin", "THEME_RULES_SET", "theme:$id", "${rules.size} reglas")
            emit("themes.updated", adminOnly = true)
        }
        return get(id)
    }

    /**
     * Inclusión o exclusión manual de una pista. Con [applyToSession] (la temática debe ser la de la sesión en marcha) el
     * recálculo del catálogo ocurre en la misma transacción.
     */
    suspend fun setOverride(id: Long, trackId: Long, action: String, applyToSession: Boolean) = writer.write {
        val act = runCatching { OverrideAction.valueOf(action) }.getOrNull() ?: throw ApiError.validation("action debe ser INCLUDE o EXCLUDE")
        val theme = db.themes().get(id) ?: throw ApiError.notFound()
        db.tracks().get(trackId) ?: throw ApiError.notFound()
        db.themes().putOverride(ThemeTrackOverride(id, trackId, act.name, clock.nowMs(), "admin"))
        db.themes().update(theme.copy(updatedAt = clock.nowMs()))
        audit.record("admin", "THEME_OVERRIDE_SET", "theme:$id", "track:$trackId $act")
        emit("themes.updated", adminOnly = true)
        if (applyToSession) sessions.recomputeFor(this, id)
    }

    /** “Retirar la exclusión/inclusión”: la pista vuelve a depender solo de las reglas. */
    suspend fun clearOverride(id: Long, trackId: Long, applyToSession: Boolean) = writer.write {
        val theme = db.themes().get(id) ?: throw ApiError.notFound()
        if (db.themes().deleteOverride(id, trackId) == 0) throw ApiError.notFound()
        db.themes().update(theme.copy(updatedAt = clock.nowMs()))
        audit.record("admin", "THEME_OVERRIDE_CLEARED", "theme:$id", "track:$trackId")
        emit("themes.updated", adminOnly = true)
        if (applyToSession) sessions.recomputeFor(this, id)
    }

    /** `view`: VOTABLE o un motivo de descarte (EXCLUDED_MANUAL, EXCLUDED_RULE, UNAVAILABLE, BLOCKED). */
    suspend fun preview(id: Long, view: String, page: Int, pageSize: Int): PreviewDto {
        val reason = if (view == "VOTABLE") null else runCatching { Discard.valueOf(view) }.getOrNull() ?: throw ApiError.validation("view no válida")
        val keep = { v: Verdict -> v.discard == reason }
        val loaded = db.loadTheme(id)
        val ev = db.evaluate(loaded.spec)
        val ids = db.themes().orderedTrackIds().filter { ev.verdicts[it]?.let(keep) == true }
        val slice = ids.drop(page * pageSize).take(pageSize)
        val byId = db.tracks().getAll(slice).associateBy { it.id }
        val tagRows = db.tags().forTracks(slice).groupBy { it.trackId }
        val items = slice.map { tid ->
            val v = ev.verdicts.getValue(tid)
            PreviewItem(byId.getValue(tid).toDto(tagRows[tid].orEmpty()), v.origin.name, v.discard?.name)
        }
        return PreviewDto(
            total = ev.votable.size,
            selected = ev.selected.size,
            breakdown = Breakdown(ev.votableByOrigin(Origin.RULE), ev.votableByOrigin(Origin.INCLUDE)),
            discarded = Discard.entries.associate { it.name to ev.discarded(it) },
            warnings = db.warnings(loaded, ev, minCatalogSize()),
            previewHash = ev.hash,
            view = view,
            items = Page(items, page, pageSize, ids.size),
        )
    }

    /** Plantillas editables de la primera ejecución (docs/themes.md §7). Solo si aún no hay ninguna temática. */
    suspend fun seedDefaults() {
        if (db.themes().count() > 0) return
        writer.write {
            suspend fun tag(category: String, name: String) = tags.getOrCreate(category, name).id
            fun inc(tagId: Long) = RuleDto("INCLUDE", "TAG", tagId)
            suspend fun template(name: String, description: String, mode: String, rules: List<RuleDto>) {
                val now = clock.nowMs()
                val id = db.themes().insert(Theme(name = name, normalizedName = Text.normalize(name), description = description, matchMode = mode, createdAt = now, updatedAt = now))
                storeRules(id, rules)
            }
            template("Años 80", "Canciones de la década de 1980", "ANY", listOf(inc(tag("DECADE", "1980s"))))
            template("Pop de los 90", "Pop de la década de 1990", "ALL", listOf(inc(tag("GENRE", "Pop")), inc(tag("DECADE", "1990s"))))
            template("Rock clásico", "Rock de 1955 a 1989", "ALL", listOf(inc(tag("GENRE", "Rock")), RuleDto("INCLUDE", "YEAR_RANGE", yearFrom = 1955, yearTo = 1989)))
            template("Música española", "Canciones en español", "ANY", listOf(inc(tag("LANGUAGE", "Español"))))
            template("Fiesta latina", "Latino y reguetón", "ANY", listOf(inc(tag("GENRE", "Latino")), inc(tag("GENRE", "Reggaeton"))))
            template("Indie y alternativa", "Indie y alternativo", "ANY", listOf(inc(tag("GENRE", "Indie")), inc(tag("GENRE", "Alternativo"))))
            template("Para bailar", "Canciones para bailar", "ANY", listOf(inc(tag("OCCASION", "Baile")), inc(tag("GENRE", "Disco"))))
            template("Baladas", "Baladas y canciones lentas", "ANY", listOf(inc(tag("GENRE", "Balada"))))
            template("Fiesta de verano", "Ritmos de verano", "ANY", listOf(inc(tag("GENRE", "Latino")), inc(tag("GENRE", "Reggaeton")), inc(tag("OCCASION", "Baile"))))
            template("Selección personalizada", "Sin reglas: solo las canciones que añadas a mano", "ANY", emptyList())
            audit.record("system", "THEMES_SEEDED", details = "10 plantillas")
        }
    }

    // --- internos ---

    private suspend fun detail(l: LoadedTheme): ThemeDetail {
        val tagsById = db.tags().getAll(l.rules.mapNotNull { it.tagId }.distinct()).associateBy { it.id }
        val tracksById = db.tracks().getAll(l.overrides.map { it.trackId }).associateBy { it.id }
        val tagRows = db.tags().forTracks(tracksById.keys.toList()).groupBy { it.trackId }
        return ThemeDetail(
            id = l.theme.id, name = l.theme.name, description = l.theme.description, matchMode = l.theme.matchMode,
            archived = l.theme.archived, active = db.sessions().active()?.themeId == l.theme.id,
            rules = l.rules.map { r -> r.toDto(tagsById[r.tagId]) },
            overrides = l.overrides.mapNotNull { o -> tracksById[o.trackId]?.let { OverrideDto(o.action, o.createdAt, it.toDto(tagRows[o.trackId].orEmpty())) } },
            updatedAt = l.theme.updatedAt,
        )
    }

    private suspend fun storeRules(themeId: Long, rules: List<RuleDto>) {
        if (rules.size > MAX_RULES) throw ApiError.validation("Máximo $MAX_RULES reglas")
        val rows = rules.mapIndexed { i, r ->
            if (r.mode != "INCLUDE" && r.mode != "EXCLUDE") throw ApiError.validation("Regla ${i + 1}: mode debe ser INCLUDE o EXCLUDE")
            when (r.type) {
                "TAG" -> {
                    val tag = db.tags().get(r.tagId ?: throw ApiError.validation("Regla ${i + 1}: falta tagId")) ?: throw ApiError.validation("Regla ${i + 1}: la etiqueta no existe")
                    if (tag.mergedIntoId != null) throw ApiError.conflict("TAG_MERGED", "Regla ${i + 1}: «${tag.name}» fue fusionada en otra etiqueta")
                    ThemeRule(themeId = themeId, mode = r.mode, type = "TAG", tagId = tag.id, position = i)
                }
                "YEAR_RANGE" -> {
                    if (r.yearFrom == null && r.yearTo == null) throw ApiError.validation("Regla ${i + 1}: indica al menos un año")
                    listOfNotNull(r.yearFrom, r.yearTo).forEach { if (it !in 1900..2100) throw ApiError.validation("Regla ${i + 1}: año fuera de rango") }
                    if (r.yearFrom != null && r.yearTo != null && r.yearFrom > r.yearTo) throw ApiError.validation("Regla ${i + 1}: el año inicial es posterior al final")
                    ThemeRule(themeId = themeId, mode = r.mode, type = "YEAR_RANGE", yearFrom = r.yearFrom, yearTo = r.yearTo, position = i)
                }
                "ALL_LIBRARY" -> {
                    if (r.mode != "INCLUDE") throw ApiError.validation("Regla ${i + 1}: «toda la biblioteca» solo puede incluir")
                    ThemeRule(themeId = themeId, mode = "INCLUDE", type = "ALL_LIBRARY", position = i)
                }
                else -> throw ApiError.validation("Regla ${i + 1}: tipo no válido")
            }
        }
        db.themes().deleteRules(themeId)
        db.themes().insertRules(rows)
    }

    private fun ThemeRule.toDto(tag: Tag?) = RuleDto(
        mode = mode, type = type, tagId = tagId, yearFrom = yearFrom, yearTo = yearTo,
        invalid = type == "TAG" && (tag == null || !tag.active || tag.mergedIntoId != null), tagName = tag?.name,
    )

    private class Valid(val name: String, val normalized: String, val description: String?)

    private fun validate(req: ThemeRequest): Valid {
        val name = req.name.trim().replace(Regex("\\s+"), " ")
        if (name.isEmpty() || name.length > MAX_NAME) throw ApiError.validation("El nombre debe tener entre 1 y $MAX_NAME caracteres")
        val description = req.description?.trim()?.takeIf { it.isNotEmpty() }
        if (description != null && description.length > 300) throw ApiError.validation("Descripción demasiado larga")
        if (req.matchMode != "ALL" && req.matchMode != "ANY") throw ApiError.validation("matchMode debe ser ALL o ANY")
        return Valid(name, Text.normalize(name), description)
    }

    private fun duplicate(name: String) = ApiError.conflict("THEME_DUPLICATE", "Ya existe una temática «$name»")

    companion object {
        private const val MAX_NAME = 80
        private const val MAX_RULES = 50
    }
}
