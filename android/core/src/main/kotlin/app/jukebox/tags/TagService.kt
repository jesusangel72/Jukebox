package app.jukebox.tags

import app.jukebox.admin.AuditService
import app.jukebox.errors.ApiError
import app.jukebox.library.TagDto
import app.jukebox.library.Text
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.DomainWriter
import app.jukebox.persistence.Tag
import app.jukebox.time.Clock

object TagCategory {
    val ALL = listOf("GENRE", "DECADE", "MOOD", "ENERGY", "DANCEABILITY", "LANGUAGE", "OCCASION", "CUSTOM")
}

class TagService(
    private val db: AppDatabase,
    private val writer: DomainWriter,
    private val audit: AuditService,
    private val clock: Clock,
) {
    private val color = Regex("^#[0-9a-fA-F]{6}$")

    suspend fun list(): List<TagDto> = db.tags().allWithCounts().map {
        TagDto(it.id, it.name, it.category, it.description, it.color, it.icon, it.active, it.trackCount)
    }

    /** Etiquetas de partida (sugerencias editables). Solo si aún no existe ninguna. */
    suspend fun seedDefaults() {
        if (db.tags().count() > 0) return
        writer.write {
            (1950..2020 step 10).forEach { getOrCreate("DECADE", "${it}s") }
            listOf("Energía alta", "Energía media", "Energía baja").forEach { getOrCreate("ENERGY", it) }
            listOf("Español", "Inglés").forEach { getOrCreate("LANGUAGE", it) }
            listOf("Baile", "Cena", "Cierre").forEach { getOrCreate("OCCASION", it) }
        }
    }

    suspend fun create(name: String, category: String, description: String?, color: String?, icon: String?): Tag =
        writer.write {
            val v = validate(name, category, description, color, icon)
            if (db.tags().find(category, v.normalized) != null) throw duplicate(v.name)
            val id = db.tags().insert(Tag(name = v.name, normalizedName = v.normalized, category = category, description = description, color = color, icon = icon, createdAt = clock.nowMs()))
            audit.record("admin", "TAG_CREATED", "tag:$id", "${category}/${v.name}")
            emit("tags.updated", adminOnly = true)
            db.tags().get(id)!!
        }

    /** Sustituye nombre, descripción, color e icono. La categoría no cambia nunca. */
    suspend fun update(id: Long, name: String, description: String?, color: String?, icon: String?): Tag =
        writer.write {
            val tag = db.tags().get(id) ?: throw ApiError.notFound()
            val v = validate(name, tag.category, description, color, icon)
            db.tags().find(tag.category, v.normalized)?.takeIf { it.id != id }?.let { throw duplicate(v.name) }
            val updated = tag.copy(name = v.name, normalizedName = v.normalized, description = description, color = color, icon = icon)
            db.tags().update(updated)
            audit.record("admin", "TAG_UPDATED", "tag:$id", v.name)
            emit("tags.updated", adminOnly = true)
            updated
        }

    /** Desactivar no borra asignaciones: la etiqueta deja de ofrecerse y las reglas que la usen quedan inválidas. */
    suspend fun setActive(id: Long, active: Boolean): Tag = writer.write {
        val tag = db.tags().get(id) ?: throw ApiError.notFound()
        if (tag.mergedIntoId != null) throw ApiError.conflict("TAG_MERGED", "La etiqueta ya fue fusionada")
        val updated = tag.copy(active = active)
        db.tags().update(updated)
        audit.record("admin", if (active) "TAG_ACTIVATED" else "TAG_DEACTIVATED", "tag:$id")
        emit("tags.updated", adminOnly = true)
        updated
    }

    /** Fusiona [fromId] en [intoId] (misma categoría). La etiqueta origen queda inactiva con `mergedIntoId`. Devuelve nº de pistas movidas. */
    suspend fun merge(fromId: Long, intoId: Long): Int = writer.write {
        if (fromId == intoId) throw ApiError.validation("No se puede fusionar una etiqueta consigo misma")
        val from = db.tags().get(fromId) ?: throw ApiError.notFound()
        val into = db.tags().get(intoId) ?: throw ApiError.notFound()
        if (from.category != into.category) throw ApiError.validation("Solo se pueden fusionar etiquetas de la misma categoría")
        if (from.mergedIntoId != null || into.mergedIntoId != null || !into.active) {
            throw ApiError.conflict("TAG_MERGED", "La etiqueta destino debe estar activa y no fusionada")
        }
        val moved = db.tags().allWithCounts().first { it.id == fromId }.trackCount
        db.tags().copyAssignments(fromId, intoId)
        db.tags().clearAssignments(fromId)
        db.themes().retargetTag(fromId, intoId) // las reglas de temáticas siguen funcionando con la etiqueta destino
        db.tags().update(from.copy(active = false, mergedIntoId = intoId))
        audit.record("admin", "TAG_MERGED", "tag:$fromId", "into:$intoId, tracks:$moved")
        emit("tags.updated", adminOnly = true)
        moved
    }

    /** Obtiene o crea una etiqueta (para inferencias y semillas). Debe llamarse dentro de una transacción de escritura. */
    suspend fun getOrCreate(category: String, name: String): Tag {
        val clean = name.trim().replace(Regex("\\s+"), " ").take(MAX_NAME)
        val normalized = Text.normalize(clean)
        return db.tags().find(category, normalized)
            ?: db.tags().insert(Tag(name = clean, normalizedName = normalized, category = category, createdAt = clock.nowMs()))
                .let { db.tags().get(it)!! }
    }

    private class Valid(val name: String, val normalized: String)

    private fun validate(name: String, category: String, description: String?, color: String?, icon: String?): Valid {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty() || clean.length > MAX_NAME) throw ApiError.validation("El nombre debe tener entre 1 y $MAX_NAME caracteres")
        if (category !in TagCategory.ALL) throw ApiError.validation("Categoría no válida")
        if (description != null && description.length > 200) throw ApiError.validation("Descripción demasiado larga")
        if (color != null && !this.color.matches(color)) throw ApiError.validation("El color debe ser #RRGGBB")
        if (icon != null && icon.length > 16) throw ApiError.validation("Icono demasiado largo")
        return Valid(clean, Text.normalize(clean))
    }

    private fun duplicate(name: String) = ApiError.conflict("TAG_DUPLICATE", "Ya existe una etiqueta «$name» en esa categoría")

    private companion object {
        const val MAX_NAME = 50
    }
}
