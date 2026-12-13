package app.jukebox

import app.jukebox.themes.Condition
import app.jukebox.themes.Discard
import app.jukebox.themes.MatchMode
import app.jukebox.themes.OverrideAction
import app.jukebox.themes.Origin
import app.jukebox.themes.Rule
import app.jukebox.themes.ThemeEngine
import app.jukebox.themes.ThemeSpec
import app.jukebox.themes.TrackFact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Motor de reglas puro: sin base de datos. Cubre la precedencia de docs/themes.md §1. */
class ThemeEngineTest {
    private val t80 = 80L // etiqueta 1980s
    private val excl = 99L // etiqueta de exclusión (p. ej. “Villancicos”)

    private fun fact(id: Long, year: Int? = 1985, available: Boolean = true, blocked: Boolean = false) = TrackFact(id, year, available, blocked)

    private fun eval(
        rules: List<Rule>,
        overrides: Map<Long, OverrideAction> = emptyMap(),
        mode: MatchMode = MatchMode.ANY,
        tracks: List<TrackFact>,
        tags: Map<Long, Set<Long>> = emptyMap(),
        usable: Set<Long> = setOf(t80, excl),
    ) = ThemeEngine.evaluate(ThemeSpec(mode, rules, overrides), tracks, tags, usable)

    private val include80 = Rule(false, Condition.HasTag(t80))

    @Test
    fun `ejemplo Anos 80 - reglas mas inclusion manual de 1979 menos exclusion manual y las no disponibles`() {
        val tracks = listOf(fact(1), fact(2, year = 1979), fact(3), fact(4), fact(5, available = false), fact(6, year = 1999))
        val ev = eval(
            listOf(include80), mapOf(2L to OverrideAction.INCLUDE, 3L to OverrideAction.EXCLUDE), tracks = tracks,
            tags = mapOf(1L to setOf(t80), 3L to setOf(t80), 4L to setOf(t80), 5L to setOf(t80)),
        )
        assertEquals(listOf(1L, 2L, 4L), ev.votable)
        assertEquals(Origin.INCLUDE, ev.selected.getValue(2))
        assertEquals(Origin.RULE, ev.selected.getValue(1))
        assertEquals(Discard.EXCLUDED_MANUAL, ev.verdicts.getValue(3).discard)
        assertEquals(Discard.UNAVAILABLE, ev.verdicts.getValue(5).discard)
        assertTrue(6L !in ev.verdicts, "una pista que nadie propone no aparece")
    }

    @Test
    fun `precedencia - tecnico, exclusion manual, inclusion manual, exclusion por regla, inclusion por regla`() {
        val tracks = listOf(fact(1), fact(2), fact(3), fact(4), fact(5, available = false), fact(6, blocked = true), fact(7, available = false))
        val tags = mapOf(
            1L to setOf(t80), 2L to setOf(t80, excl), 3L to setOf(t80, excl), 4L to setOf(t80),
            5L to setOf(t80), 6L to setOf(t80), 7L to setOf(t80, excl),
        )
        val ev = eval(
            listOf(include80, Rule(true, Condition.HasTag(excl))),
            mapOf(3L to OverrideAction.INCLUDE, 4L to OverrideAction.EXCLUDE, 7L to OverrideAction.INCLUDE),
            tracks = tracks, tags = tags,
        )
        assertEquals(null, ev.verdicts.getValue(1).discard, "regla include")
        assertEquals(Discard.EXCLUDED_RULE, ev.verdicts.getValue(2).discard, "regla exclude vence a la regla include")
        assertEquals(null, ev.verdicts.getValue(3).discard, "inclusion manual vence a la regla exclude")
        assertEquals(Origin.INCLUDE, ev.verdicts.getValue(3).origin)
        assertEquals(Discard.EXCLUDED_MANUAL, ev.verdicts.getValue(4).discard, "exclusion manual vence a la regla include")
        assertEquals(Discard.UNAVAILABLE, ev.verdicts.getValue(5).discard)
        assertEquals(Discard.BLOCKED, ev.verdicts.getValue(6).discard)
        assertEquals(Discard.UNAVAILABLE, ev.verdicts.getValue(7).discard, "el filtro tecnico vence a la inclusion manual")
        assertEquals(listOf(1L, 3L), ev.votable)
        assertEquals(setOf(1L, 3L, 5L, 6L, 7L), ev.selected.keys, "la seleccion conserva las no reproducibles; lo votable las filtra en cada momento")
    }

    @Test
    fun `una inclusion manual que las reglas ya daban sigue contando como regla`() {
        val ev = eval(listOf(include80), mapOf(1L to OverrideAction.INCLUDE), tracks = listOf(fact(1)), tags = mapOf(1L to setOf(t80)))
        assertEquals(Origin.RULE, ev.verdicts.getValue(1).origin)
    }

    @Test
    fun `ALL exige todas las reglas include y ANY basta con una`() {
        val rules = listOf(include80, Rule(false, Condition.YearRange(1980, 1984)))
        val tracks = listOf(fact(1, 1982), fact(2, 1988), fact(3, 1982))
        val tags = mapOf(1L to setOf(t80), 2L to setOf(t80))
        assertEquals(listOf(1L), eval(rules, mode = MatchMode.ALL, tracks = tracks, tags = tags).votable)
        assertEquals(listOf(1L, 2L, 3L), eval(rules, mode = MatchMode.ANY, tracks = tracks, tags = tags).votable)
    }

    @Test
    fun `sin reglas include la tematica queda vacia salvo inclusiones manuales, aunque haya reglas exclude`() {
        val tracks = listOf(fact(1), fact(2))
        assertTrue(eval(emptyList(), tracks = tracks).votable.isEmpty())
        assertTrue(eval(listOf(Rule(true, Condition.HasTag(excl))), tracks = tracks, tags = mapOf(1L to setOf(excl))).votable.isEmpty())
        assertEquals(listOf(2L), eval(emptyList(), mapOf(2L to OverrideAction.INCLUDE), tracks = tracks).votable)
    }

    @Test
    fun `ALL_LIBRARY incluye todo y los rangos de anos tratan los extremos abiertos y las pistas sin ano`() {
        val tracks = listOf(fact(1, 1960), fact(2, 1990), fact(3, null))
        assertEquals(listOf(1L, 2L, 3L), eval(listOf(Rule(false, Condition.AllLibrary)), tracks = tracks).votable)
        assertEquals(listOf(2L), eval(listOf(Rule(false, Condition.YearRange(1990, null))), tracks = tracks).votable)
        assertEquals(listOf(1L), eval(listOf(Rule(false, Condition.YearRange(null, 1970))), tracks = tracks).votable)
        // ALL_LIBRARY menos una regla de exclusion por anos
        val ev = eval(listOf(Rule(false, Condition.AllLibrary), Rule(true, Condition.YearRange(1950, 1969))), tracks = tracks)
        assertEquals(listOf(2L, 3L), ev.votable)
        assertEquals(Discard.EXCLUDED_RULE, ev.verdicts.getValue(1).discard)
    }

    @Test
    fun `una regla con etiqueta desactivada no coincide con nada y se marca invalida`() {
        val rules = listOf(include80, Rule(false, Condition.HasTag(7)))
        val tracks = listOf(fact(1))
        val tags = mapOf(1L to setOf(t80, 7L))
        val ev = eval(rules, tracks = tracks, tags = tags, usable = setOf(t80)) // 7 no está entre las etiquetas utilizables
        assertEquals(listOf(1), ev.invalidRules, "la regla de la posición 1 (0-based) es inválida")
        assertEquals(listOf(1L), ev.votable, "en ANY la válida sigue funcionando")
        assertTrue(eval(rules, mode = MatchMode.ALL, tracks = tracks, tags = tags, usable = setOf(t80)).votable.isEmpty(), "en ALL una regla imposible vacía el catálogo")
    }

    @Test
    fun `la huella cambia con cualquier diferencia visible y no depende del orden de entrada`() {
        val tracks = listOf(fact(1), fact(2), fact(3))
        val tags = mapOf(1L to setOf(t80), 2L to setOf(t80), 3L to setOf(t80))
        val base = eval(listOf(include80), tracks = tracks, tags = tags)
        assertEquals(base.hash, eval(listOf(include80), tracks = tracks.reversed(), tags = tags).hash)
        assertNotEquals(base.hash, eval(listOf(include80), mapOf(2L to OverrideAction.EXCLUDE), tracks = tracks, tags = tags).hash)
        assertNotEquals(base.hash, eval(listOf(include80), tracks = listOf(fact(1), fact(2), fact(3, available = false)), tags = tags).hash)
    }
}
