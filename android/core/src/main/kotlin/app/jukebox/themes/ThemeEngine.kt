package app.jukebox.themes

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Motor de reglas de temáticas: funciones puras, sin base de datos ni red (docs/themes.md §1). */

enum class MatchMode { ALL, ANY }

enum class OverrideAction { INCLUDE, EXCLUDE }

sealed interface Condition {
    data class HasTag(val tagId: Long) : Condition

    /** Año efectivo en [from, to]; un extremo nulo = abierto. Las pistas sin año nunca coinciden. */
    data class YearRange(val from: Int?, val to: Int?) : Condition

    data object AllLibrary : Condition
}

data class Rule(val exclude: Boolean, val condition: Condition)

data class ThemeSpec(
    val matchMode: MatchMode,
    val rules: List<Rule>,
    val overrides: Map<Long, OverrideAction>,
)

/** Lo mínimo que el motor necesita de una pista. `year` es el año efectivo (manual si existe). */
data class TrackFact(val id: Long, val year: Int?, val available: Boolean, val blocked: Boolean)

/** Cómo entra una pista en la selección: por las reglas o por una inclusión manual que las reglas no daban. */
enum class Origin { RULE, INCLUDE }

/** Por qué una pista candidata no es votable. */
enum class Discard { EXCLUDED_MANUAL, EXCLUDED_RULE, UNAVAILABLE, BLOCKED }

class Verdict(val origin: Origin, val discard: Discard?)

/**
 * Resultado de evaluar una temática. Solo contiene las pistas *candidatas* (las que las reglas o una inclusión manual
 * proponían); el resto de la biblioteca no aparece.
 */
class Evaluation(
    val verdicts: Map<Long, Verdict>,
    /** Posiciones (0-based) de las reglas que no pueden coincidir con nada (etiqueta desactivada, fusionada o inexistente). */
    val invalidRules: List<Int>,
) {
    private val technical = setOf(Discard.UNAVAILABLE, Discard.BLOCKED)

    /** Selección de la temática: lo que se materializa en `session_track` (antes del filtro técnico). */
    val selected: Map<Long, Origin> by lazy {
        verdicts.filterValues { it.discard == null || it.discard in technical }.mapValues { it.value.origin }
    }

    val votable: List<Long> by lazy { verdicts.filterValues { it.discard == null }.keys.sorted() }

    fun discarded(reason: Discard): Int = verdicts.values.count { it.discard == reason }

    fun votableByOrigin(origin: Origin): Int = verdicts.values.count { it.discard == null && it.origin == origin }

    /** Huella de todo lo que ve la vista previa; la confirmación falla (PREVIEW_STALE) si el resultado cambió. */
    val hash: String by lazy {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(10)
        for (id in verdicts.keys.sorted()) {
            val v = verdicts.getValue(id)
            buf.clear()
            buf.putLong(id).put(v.origin.ordinal.toByte()).put((v.discard?.ordinal ?: -1).toByte())
            md.update(buf.array(), 0, 10)
        }
        md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }
}

object ThemeEngine {
    /**
     * @param tagsByTrack etiquetas de cada pista (basta con las que aparecen en las reglas).
     * @param usableTags etiquetas activas y no fusionadas; una regla con otra etiqueta no coincide con nada.
     *
     * Precedencia (de mayor a menor): filtro técnico → exclusión manual → inclusión manual → reglas EXCLUDE → reglas INCLUDE.
     */
    fun evaluate(
        spec: ThemeSpec,
        tracks: Collection<TrackFact>,
        tagsByTrack: Map<Long, Set<Long>>,
        usableTags: Set<Long>,
    ): Evaluation {
        val include = spec.rules.filter { !it.exclude }
        val exclude = spec.rules.filter { it.exclude }
        val invalid = spec.rules.withIndex()
            .filter { (_, r) -> (r.condition as? Condition.HasTag)?.let { it.tagId !in usableTags } == true }
            .map { it.index }

        fun matches(c: Condition, t: TrackFact): Boolean = when (c) {
            is Condition.HasTag -> c.tagId in usableTags && c.tagId in (tagsByTrack[t.id] ?: emptySet())
            is Condition.YearRange -> t.year?.let { y -> (c.from == null || y >= c.from) && (c.to == null || y <= c.to) } ?: false
            Condition.AllLibrary -> true
        }

        val verdicts = HashMap<Long, Verdict>()
        for (t in tracks) {
            val includeMatch = include.isNotEmpty() && when (spec.matchMode) {
                MatchMode.ALL -> include.all { matches(it.condition, t) }
                MatchMode.ANY -> include.any { matches(it.condition, t) }
            }
            val manual = spec.overrides[t.id]
            val manualIn = manual == OverrideAction.INCLUDE
            if (!includeMatch && !manualIn) continue // ni las reglas ni el administrador la proponen
            val excludeMatch = exclude.any { matches(it.condition, t) }
            val viaRules = includeMatch && !excludeMatch
            val origin = if (manualIn && !viaRules) Origin.INCLUDE else Origin.RULE
            val discard = when {
                manual == OverrideAction.EXCLUDE -> Discard.EXCLUDED_MANUAL
                !manualIn && excludeMatch -> Discard.EXCLUDED_RULE
                !t.available -> Discard.UNAVAILABLE
                t.blocked -> Discard.BLOCKED
                else -> null
            }
            verdicts[t.id] = Verdict(origin, discard)
        }
        return Evaluation(verdicts, invalid)
    }
}
