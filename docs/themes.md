# Temáticas, sesiones y catálogo votable

Una **temática** (`theme`) es una configuración reutilizable. Una **sesión** (`music_session`) es una ejecución concreta de una
temática. Editar una temática nunca altera una sesión en marcha hasta que el administrador aplica los cambios.

## 1. Reglas y precedencia

Entradas por temática:
- `match_mode`: `ALL` o `ANY` — cómo se combinan las reglas **INCLUDE**.
- Reglas `theme_rule` con `mode = INCLUDE | EXCLUDE` y `type`:
  - `TAG` — la pista tiene la etiqueta (la década es una etiqueta de categoría `DECADE`, p. ej. `1980s`).
  - `YEAR_RANGE` — año efectivo en `[from, to]`, con año efectivo = `release_year_manual ?? release_year`. Pistas sin año no coinciden.
  - `ALL_LIBRARY` — toda la biblioteca (necesaria de forma explícita; ver abajo).
- Overrides manuales `theme_track_override`: `INCLUDE | EXCLUDE` por pista.

Definiciones (conjuntos de pistas):

```
includeMatch = si no hay reglas INCLUDE            → ∅       (no “todo”: una temática sin reglas solo tiene sus inclusiones manuales)
               si match_mode = ALL                 → pistas que cumplen TODAS las reglas INCLUDE
               si match_mode = ANY                 → pistas que cumplen AL MENOS UNA
excludeMatch = pistas que cumplen CUALQUIER regla EXCLUDE
auto         = includeMatch − excludeMatch
manualIn     = overrides con action = INCLUDE
manualOut    = overrides con action = EXCLUDE

seleccion    = (auto ∪ manualIn) − manualOut
votable      = seleccion ∩ { available ∧ ¬blocked }          ← filtro técnico, siempre al final
```

**Orden de precedencia (de mayor a menor):**
1. Filtro técnico/administrativo: pista no disponible o bloqueada **nunca** es votable.
2. Exclusión manual (`manualOut`): vence a todo lo demás.
3. Inclusión manual (`manualIn`): vence a las reglas automáticas, incluidas las reglas EXCLUDE.
4. Reglas EXCLUDE.
5. Reglas INCLUDE.

“Retirar la exclusión” = borrar la fila de override; la pista vuelve a depender de las reglas y de las inclusiones.
Cambiar un override de EXCLUDE a INCLUDE = *upsert* de la misma fila (la clave `(theme_id, track_id)` impide contradicciones).

Ejemplo (“Años 80”): regla `TAG 1980s`; inclusión manual de una pista de 1979; exclusión manual de una pista de 1985 →
catálogo = pistas con `1980s` + la de 1979 − la de 1985 − las no disponibles.

Casos límite definidos:
- Regla que apunta a una etiqueta **desactivada** o archivada: no coincide con nada y se marca como inválida; la validación de
  activación emite una advertencia y la vista previa lo indica.
- Pistas añadidas a la temática no modifican sus etiquetas (los overrides viven en `theme_track_override`, no en `track_tag`).
- La evaluación es una función pura `evaluate(theme, tracks, trackTags) → Set<TrackId>` en `:core/themes`, usada por la vista previa
  y por la activación. Esto hace que **preview ≡ catálogo activado** salvo que la biblioteca cambie entre ambas llamadas; la
  activación devuelve el recuento y un `previewHash` para que la confirmación falle si el resultado cambió (`409 PREVIEW_STALE`).

## 2. Vista previa y validación

`GET /admin/themes/{id}/preview` devuelve: recuento total, desglose (`RULE`, `INCLUDE`), pistas descartadas por motivo
(`EXCLUDED_MANUAL`, `EXCLUDED_RULE`, `UNAVAILABLE`, `BLOCKED`), advertencias y una página de pistas (paginada, filtrable) más `previewHash`.

Advertencias: catálogo vacío (**bloquea** la activación), menos de `settings.minCatalogSize` pistas (por defecto 20, avisa),
reglas inválidas, pistas incluidas manualmente que están no disponibles (error administrativo visible).

## 3. Activación de sesión

Transacción única en `SessionService.activate(themeId, previewHash, transition)`:

1. Validar: temática no archivada, catálogo no vacío, `previewHash` vigente.
2. Cerrar la sesión activa (si la hay): `status=ENDED`, `end_reason=REPLACED`.
3. Aplicar la política de transición (§4) a votos y cola.
4. Crear `music_session` con `theme_name_snapshot` y `config_snapshot`.
5. Materializar `session_track` con el resultado de `evaluate`.
6. Actualizar `app_state.active_music_session_id`.
7. Registrar en `audit_log`.
8. Tras el *commit*: publicar `session.updated`, `theme.updated`, `catalog.updated`, `queue.updated`, `votes.updated`.

Si cualquier paso falla, no cambia nada. El diálogo de confirmación del admin muestra: recuento, advertencias, canciones manuales
pendientes que se perderán y la política elegida.

## 4. Política de transición entre sesiones

Parámetros del diálogo (valores por defecto en negrita):

| Elemento | Opciones | Efecto |
|---|---|---|
| Canción sonando | **`FINISH_CURRENT`** / `SKIP_NOW` | Termina sola (sigue en la sesión anterior, ya cerrada) o se salta ahora |
| Canción reservada (siguiente) | siempre cancelada si es `VOTED`/`AUTOFILL`; `ADMIN` sigue la regla de entradas manuales | `SKIPPED`, `end_reason=SESSION_CHANGED` |
| Entradas manuales pendientes | **`CLEAR`** / `KEEP` | `CLEAR`: `SKIPPED`; `KEEP`: se reasignan a la nueva sesión conservando orden y carril |
| Votos vigentes | siempre anulados | `VOIDED / SESSION_ENDED` + **reembolso del cooldown** (los votantes pueden votar en la nueva temática) |
| Votos entre temáticas | **nunca se transfieren** | — |

Recuperación tras reinicio durante una activación: al ser una transacción, solo existe el estado anterior o el nuevo.

## 5. Cambios con la sesión en marcha

La edición de una temática (reglas, overrides) **no afecta** a la sesión activa. En el panel aparece “Cambios sin aplicar” con
el diff (pistas que entrarían / saldrían). “Aplicar” ejecuta `SessionService.recomputeCatalog` en una transacción:

- Recalcula `session_track`, incrementa `catalog_version`, registra en `audit_log` y publica `catalog.updated`.
- Pistas que salen del catálogo: ver [voting-rules.md §6](voting-rules.md#6-cambios-de-catálogo-en-caliente) (votos anulados y reembolsados, nuevos votos rechazados).
- La canción que suena **no se interrumpe** salvo acción explícita “Saltar”.

Las acciones rápidas “Excluir de esta temática” / “Incluir” durante una sesión escriben un override en la temática y aplican el
recálculo en la misma transacción. Quien quiera un cambio efímero debe *duplicar* la temática.

## 6. Historial

`music_session` se conserva siempre (con snapshot de configuración); `vote` y `queue_entry` referencian la sesión, de modo que “qué
sonó y por qué en la fiesta del sábado” sigue siendo consultable aunque la temática se edite o la pista desaparezca. Borrar una
temática con sesiones es imposible (`RESTRICT`): se archiva.

## 7. Decisiones de implementación

- **`session_track` guarda la *selección*, no lo votable.** El filtro técnico (`available ∧ ¬blocked`) se aplica siempre al leer (`votableCount`),
  así una pista que reaparece o se desbloquea vuelve al catálogo sin tocar la sesión. La vista previa y `total` cuentan lo votable;
  `selected` incluye las no reproducibles.
- **Candidatas y motivos de descarte.** Solo se informa de pistas que las reglas o una inclusión manual proponían. Orden de decisión:
  exclusión manual → `EXCLUDED_MANUAL`; regla EXCLUDE sin inclusión manual → `EXCLUDED_RULE`; no disponible → `UNAVAILABLE`; bloqueada → `BLOCKED`.
  Una exclusión manual sobre una pista que nadie proponía no aparece (no cambia nada).
- **`origin`**: `INCLUDE` solo si la pista entra *gracias* a la inclusión manual (las reglas no la habrían dado, o su regla EXCLUDE la quitaba); si las
  reglas ya la daban, `RULE`.
- **`previewHash`** = SHA-256 (24 hex) de `(id, origin, motivo)` de todas las candidatas ordenadas por id. Cambia con cualquier diferencia visible en la
  vista previa (incluida una pista que deja de estar disponible); `activate` y `apply` lo exigen y responden `409 PREVIEW_STALE` si no coincide.
- **Etiquetas fusionadas**: `TagService.merge` reescribe en la misma transacción las reglas que apuntaban a la etiqueta origen. No se pueden guardar reglas
  con una etiqueta fusionada (`TAG_MERGED`); con una etiqueta desactivada sí, pero la regla queda marcada como inválida y avisa.
- **Mínimo de catálogo** (`CATALOG_SMALL`): `settings.minCatalogSize` (20 por defecto), solo avisa. Catálogo vacío (`CATALOG_EMPTY`) bloquea siempre.
- **`apply` y las acciones rápidas** también bloquean si el catálogo resultante estaría vacío. Aplicar sin diferencias no sube `catalogVersion`.
- **Temática archivada**: no se puede activar; si es la de la sesión en marcha, ésta sigue hasta que se termine o se sustituya.
- **Transición**: `transition` se valida y queda en `config_snapshot` y en la auditoría; su efecto sobre votos y cola está en [voting-rules.md §8](voting-rules.md#8-decisiones-de-implementación).

## 8. Temáticas de ejemplo

Se insertan como **plantillas editables** en la primera ejecución (no son categorías obligatorias): Años 80, Pop de los 90,
Rock clásico, Música española, Fiesta latina, Indie y alternativa, Para bailar, Baladas, Fiesta de verano y “Selección personalizada”
(sin reglas, solo inclusiones manuales). Las que dependen de etiquetas que no existen se crean con reglas vacías y aviso.
