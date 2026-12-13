# Reglas de votación y cola

Todo lo de este documento se decide en el servidor, en transacciones SQLite. La web solo envía intenciones.

## 1. Identidad

El cliente se identifica por su **dirección IPv4 de origen** tal como la ve el servidor en la conexión TCP (`client.ip`). No hay cookie ni
ID enviado por la web: un navegador no puede leer ningún identificador de hardware y la MAC no es accesible para una app Android
(Android 10+) ni llega al servidor si hay routing. No se confía en `X-Forwarded-For`. El servidor solo escucha en IPv4 y rechaza
orígenes que no sean IPv4 privados, para que IPv6 (direcciones temporales rotatorias) no sirva de vía de evasión.

**Una IP no es una persona.** Casos reales: (a) el cliente cambia de IP al reconectar tras expirar la concesión DHCP o al rotar su
MAC aleatoria → obtiene un cooldown nuevo; (b) dos personas tras una misma IP (teléfono compartiendo datos, repetidor Wi-Fi con NAT)
comparten voto y cooldown; (c) quien fije una IP estática manual puede eludir el límite. Mitigaciones de red en
[deployment.md](deployment.md#1-hardware-y-red) y límites en [security.md](security.md#5-abuso-de-la-interfaz-pública).

## 2. Conceptos separados

| Concepto | Almacenamiento | Mutable |
|---|---|---|
| Historial de votos | `vote` | solo se **cierra** (`status`, `closed_at`, `closed_reason`); nunca se borra |
| Voto vigente | `active_vote` (una fila por voto; un cliente puede tener varios) | sí: se elimina al sonar la pista o al anularse |
| Puntuación efectiva | derivada de `active_vote` | no se almacena |
| Disponibilidad de la pista | `track.available/blocked` + `session_track` | sí |
| Posición en cola | derivada (§5) | no se almacena para pendientes |

Estados de un voto: `ACTIVE` → `CONSUMED` (la pista empezó a sonar) ·
`VOIDED` (anulado por decisión administrativa o indisponibilidad: `closed_reason` ∈ `TRACK_REMOVED_FROM_CATALOG, TRACK_UNAVAILABLE, TRACK_BLOCKED, SESSION_ENDED, ADMIN_REMOVED`).

## 3. Emitir un voto — `VotingService.cast(clientIp, trackId, idempotencyKey)`

Una única transacción (`DomainWriter`, `BEGIN IMMEDIATE`). Orden de comprobaciones y error devuelto:

| # | Comprobación | Código | HTTP | Extra |
|---|---|---|---|---|
| 0 | Clave de idempotencia ya vista para esta IP | — | 200 | devuelve la respuesta original |
| 1 | Hay sesión musical `ACTIVE` | `SESSION_INACTIVE` | 409 | |
| 2 | La pista existe y está en `session_track` | `TRACK_NOT_VOTABLE` | 404/409 | indistinguible para el cliente (no filtra la biblioteca) |
| 3 | `available ∧ ¬blocked` | `TRACK_UNAVAILABLE` | 409 | |
| 4 | La pista no está sonando ni reservada | `TRACK_LOCKED` | 409 | `reason: CURRENT \| NEXT` |
| 5 | Repetición: pista sonó hace menos de `trackRepeatMinutes` | `TRACK_RECENTLY_PLAYED` | 409 | `retryAfterMs` |
| 6 | Repetición: mismo artista entre las últimas `artistRepeatCount` reproducidas | `ARTIST_RECENTLY_PLAYED` | 409 | |
| 7 | *(retirada)* Antes: «ya tienes voto vigente en esa pista». Los votos se acumulan: se puede votar la misma otra vez | — | — | |
| 8 | La pista no está pendiente y la cola de votadas ya tiene `maxPendingTracks` | `QUEUE_FULL` | 409 | votar una pista ya pendiente siempre es posible |
| 9 | **Cooldown** (atómico, ver abajo) | `COOLDOWN_ACTIVE` | 429 | `retryAfterMs`, cabecera `Retry-After` |

Cooldown atómico, dentro de la misma transacción que escribe el voto:

```sql
UPDATE client SET last_vote_at = :now
 WHERE ip = :ip AND (last_vote_at IS NULL OR last_vote_at <= :now - :intervalMs);
-- filas afectadas = 0  →  COOLDOWN_ACTIVE con retryAfterMs = last_vote_at + intervalMs - now
```

La condición es una sentencia única, así que ni dos peticiones simultáneas del mismo cliente ni un fallo del mutex de aplicación
pueden eludir el intervalo. Si el resto de pasos falla, la transacción se revierte y `last_vote_at` no cambia.

Si se acepta: se inserta el nuevo `vote` (`ACTIVE`) y su fila en `active_vote`. **No se toca ningún voto anterior**: los votos de un cliente se acumulan.
Respuesta: voto, `cooldown.remainingMs`, y puntuación/posición solo si `settings.showScores`.

Notas:
- **Los votos se acumulan** cada voto aceptado suma 1 a su pista y sigue vigente hasta que la pista suena o se anula. Quien vota cada vez que vence el intervalo, también la misma canción, pesa más. La puntuación de una pista es el nº de votos vigentes (no de clientes). Con `voteIntervalMs = 0` un cliente puede acumular votos sin límite; solo lo frena el límite de tasa por IP (5/s).
- El cooldown vive en `client` (por IP), no en la sesión musical: cambiar de canción **o de temática** no lo evita (decisión 2 de [architecture.md](architecture.md#13-decisiones-de-producto)).
- Intervalo = `settings.voteIntervalMs` (por defecto 600 000). Cambiarlo afecta a las comprobaciones futuras.
- Reembolso: cuando un voto se **anula** (`VOIDED`) por motivo administrativo, `last_vote_at` del votante se pone a `NULL` en la misma transacción. `CONSUMED` no reembolsa. Con votos acumulados, anular un voto **solo reembolsa si era el último que emitió ese cliente** (`last_vote_at` coincide con su `cast_at`); si después votó otra cosa, el intervalo sigue corriendo.

## 4. Consumo de votos

Cuando una entrada pasa a `PLAYING`: **todos** los votos `ACTIVE` de esa pista (de todos los clientes, incluidos los acumulados) pasan a `CONSUMED`, se eliminan sus filas de `active_vote`
y se guarda `queue_entry.vote_count_at_start`. Los votantes pueden volver a votar cuando venza su cooldown.

## 5. Cola

### 5.1 Carriles y orden

```
[PLAYING]  [RESERVED]  →  pendientes, en este orden estricto:
  carril 0  entradas ADMIN con lane=PRIORITY        (por position ascendente)
  carril 1  pistas votadas                          (ranking de §5.2)
  carril 2  entradas ADMIN con lane=END             (por position ascendente)
  carril 3  autorrelleno (virtual, solo si no hay nada en 0–2 y settings.autofill=true)
```

El carril 2 solo suena cuando no hay pistas votadas pendientes (es “al final” de verdad). Las entradas ADMIN son `kind=ADMIN`, con
autor y marca visible; nunca se confunden con votos y no cuentan para `maxPendingTracks`.

### 5.2 Ranking de votadas (determinista)

Clave de ordenación, en este orden:
1. `score` descendente (nº de votos vigentes).
2. Desempate configurable `settings.tieBreak`:
   - `OLDEST_FIRST` (**por defecto**): menor `min(cast_at)` entre sus votos vigentes primero (quien lleva más tiempo esperando).
   - `LEAST_RECENTLY_PLAYED`: menor `last_played_at` (nunca sonadas primero), luego `OLDEST_FIRST`.
3. `track.id` ascendente (desempate final: el orden nunca es ambiguo ni aleatorio).

Pistas elegibles para el ranking: en `session_track`, `available ∧ ¬blocked`, y que no incumplan las reglas de repetición en el
momento de reservar (si las incumplen se saltan **sin perder sus votos**; se reevalúan en la siguiente reserva).

### 5.3 Reserva y estados

`PlaybackController` pide `QueueManager.reserveNext()` unos `settings.reserveLeadMs` (por defecto 15 s) antes del final de la pista
actual (o inmediatamente si no hay nada sonando). La reserva materializa la cabeza del orden como `queue_entry(status=RESERVED)`;
desde ese momento no cambia aunque lleguen votos. ExoPlayer recibe ese elemento para precarga sin huecos.

Máquina de estados de `queue_entry`:

```
PENDING ─reserve→ RESERVED ─start→ PLAYING ─end→ PLAYED
   │                  │               ├─skip (admin / SESSION_CHANGED / ADMIN_PLAY_NOW)→ SKIPPED
   └─remove→ SKIPPED  └─cancel→ SKIPPED └─error / timeout→ FAILED
```
Las pistas votadas y de autorrelleno nacen directamente en `RESERVED`. Solo las ADMIN existen en `PENDING`.

### 5.4 Acciones de administración

| Acción | Efecto |
|---|---|
| Añadir **al final** (`END`) | crea `ADMIN/END/PENDING` |
| Añadir **con prioridad** (`PRIORITY`) | crea `ADMIN/PRIORITY/PENDING` tras las prioritarias existentes |
| Reproducir **ahora** | cancela la reservada (si la hay), la actual pasa a `SKIPPED/ADMIN_PLAY_NOW` y la nueva entra directa a `PLAYING` |
| Saltar | actual → `SKIPPED/ADMIN_SKIP`; se reserva la siguiente |
| Retirar pendiente | solo ADMIN pendientes. Las votadas se retiran quitándolas del catálogo o bloqueándolas |
| Bloquear pista | `track.blocked=true` con motivo; anula votos (reembolso), cancela reserva si es ella |

Cada acción se valida en el servidor (la pista debe estar `available ∧ ¬blocked`; el modo “ahora” pide confirmación explícita en la
API: `confirm=true`), se registra en `audit_log` y emite `queue.updated`.

### 5.5 Fallos de reproducción

- Error de ExoPlayer o *watchdog* (sin llegar a `PLAYING` en `settings.startTimeoutMs`, 10 s): la entrada pasa a `FAILED` con `error`,
  `track.play_fail_count++`, y se avanza **inmediatamente** a la siguiente.
- `play_fail_count ≥ 2` consecutivos ⇒ `available=false`, `unavailable_reason=PLAY_ERROR` (visible para el admin; se anulan votos con reembolso).
- 5 fallos consecutivos de pistas distintas ⇒ el reproductor pasa a `PAUSED`, evento `admin.status.updated` con alerta (evita bucles infinitos).

### 5.6 Reinicio

Al arrancar: `PLAYING` huérfana → `SKIPPED/RESTART`; `RESERVED` huérfana → `SKIPPED/RESTART` si es votada/autorrelleno (se vuelve a
calcular), `PENDING` si es ADMIN; el estado deseado (`app_state.player_desired_state`) se restaura. Si era `PLAYING` se reanuda tras
`settings.resumeDelayMs`. Dos reproducciones simultáneas son imposibles: hay un único `PlayerEngine` por proceso y una única
entrada `PLAYING` por la condición SQL de [architecture.md §6](architecture.md#6-modelo-de-datos-room--sqlite) (`queue_entry`).

## 6. Cambios de catálogo en caliente

Al recalcular `session_track` (ver [themes.md §5](themes.md#5-cambios-con-la-sesión-en-marcha)), para cada pista **retirada**:

| Elemento | Tratamiento |
|---|---|
| Nuevos votos | rechazados (`TRACK_NOT_VOTABLE`) |
| Votos vigentes | `VOIDED / TRACK_REMOVED_FROM_CATALOG`, filas de `active_vote` eliminadas, **cooldown reembolsado**; el historial permanece |
| Puntuación efectiva | desaparece del ranking al desaparecer sus votos vigentes |
| Pista `RESERVED` votada | se cancela (`SKIPPED/CATALOG_CHANGED`) y se reserva la siguiente al instante |
| Pista `PLAYING` | **no se interrumpe** |
| Entradas ADMIN pendientes | se conservan (decisión del administrador) y la UI las marca “fuera del catálogo” |
| Registro | `audit_log` + eventos `catalog.updated`, `votes.updated`, `queue.updated` |

La misma lógica (votos `VOIDED`, `reembolso`) se aplica cuando una pista pasa a no disponible o bloqueada.
Las pistas **añadidas** al catálogo son votables inmediatamente.

## 7. Parámetros (tabla `settings`)

`voteIntervalMs` 600000 · `maxPendingTracks` 20 · `tieBreak` OLDEST_FIRST · `trackRepeatMinutes` 60 · `artistRepeatCount` 3 ·
`showScores` true · `showAdminBadge` true · `autofill` true · `reserveLeadMs` 15000 · `startTimeoutMs` 10000 ·
`resumeDelayMs` 3000 · `minCatalogSize` 20 · `publicFilterCategories` [GENRE, DECADE, MOOD] · `queuePersistence` ALWAYS (ver §5.6).
Todos con rango validado en servidor (p. ej. `voteIntervalMs` ∈ [0, 24 h]; 0 desactiva el cooldown) y registro de cambios.
Cuando `showScores=false`, el servidor **omite** puntuaciones en REST y WS (no basta con ocultarlas en la web).

## 8. Decisiones de implementación

- **Reserva inmediata si está ocioso.** Un voto o una canción manual con la cola vacía y nada sonando reserva en la misma transacción; con algo sonando, la
  reserva la pide el controlador `reserveLeadMs` antes del final y desde entonces **no cambia**, tampoco por una canción manual con prioridad.
- **`NOW`** cancela la reservada (una manual vuelve a pendiente; una votada o de autorrelleno se descarta con `ADMIN_PLAY_NOW`, **conservando sus votos**) y
  reserva otra de inmediato. Las canciones saltadas que ya habían empezado cuentan para las reglas de repetición.
- **Repetición de artista**: se mira el artista (normalizado) de las últimas `artistRepeatCount` entradas que *empezaron* (`startedAt` no nulo: sonaron o se saltaron).
  La misma comprobación se usa al votar, al listar el catálogo (`voteState`) y al reservar; una votada que incumple se salta **sin perder votos**.
- **Autorrelleno**: de las pistas reproducibles del catálogo, las que más tiempo llevan sin sonar (las nunca sonadas primero, por id), respetando las reglas de
  repetición; si el catálogo es tan pequeño que no queda ninguna, se relajan. Es determinista, no aleatorio.
- **Fallos**: `fail()` marca FAILED, suma un fallo a la pista (se pone a cero al terminar bien una reproducción) y reserva otra al instante; a los 2 fallos seguidos
  la pista pasa a `PLAY_ERROR` (no disponible) y sus votos se anulan con reembolso. `fail()` devuelve cuántos FAILED seguidos lleva la cola (el controlador
  pausa con 5). Un `FAILED` nunca bloquea la cola.
- **Transición de sesión** (activar otra temática o terminar): votos de la anterior `VOIDED/SESSION_ENDED` con reembolso; reservada cancelada salvo manual con `KEEP`;
  `FINISH_CURRENT` deja sonar la actual, `SKIP_NOW` la salta; manuales pendientes `CLEAR` (descartadas) o `KEEP` (pasan a la sesión nueva). Al *terminar* sin
  sesión nueva las manuales siempre se descartan.
- **Catálogo en caliente y no disponibles** (`apply`, bloqueo, archivo desaparecido, `PLAY_ERROR`): votos `VOIDED` con reembolso, reserva cancelada y siguiente reservada
  en la misma transacción; la que suena no se interrumpe. Las manuales pendientes se conservan y la UI de administración las marca «fuera del catálogo».
- **Reinicio** (`QueueService.recover`, al arrancar): `PLAYING` huérfana → `SKIPPED/RESTART`; `RESERVED` manual → `PENDING`; `RESERVED` votada o de autorrelleno →
  `SKIPPED/RESTART` y se vuelve a calcular con los votos, que siguen vigentes. Con `queuePersistence=CLEAR_ON_RESTART` las manuales pendientes también se descartan.
- **Reparar una pista** (`relink`): votos, votos vigentes, cola, pertenencia a catálogos de sesión y excepciones de temática pasan de la fila nueva a la antigua.
- **Eventos**: dentro de una transacción solo sale el último `queue.updated` / `votes.updated` (son estados completos). No hay fusión entre transacciones distintas
  (cada voto emite sus eventos); si un cliente lento se queda atrás, el canal lo cierra y resincroniza con `GET /state`.

### 8.1 Reproducción

- Quien hace pasar `RESERVED → PLAYING` es el `PlaybackController` cuando el motor avisa de que **suena** (`Started`), no al cargar: así una carga fallida o lenta no consume votos. El *watchdog* cuenta desde la carga.
- Una entrada `ADMIN/NOW` ya nace `PLAYING` en la cola; el controlador la carga igualmente y aplica el mismo *watchdog*.
- Al terminar (`Ended`) la siguiente se carga en el mismo instante; esa reserva salta el límite de «reintentar cada 2 s» que se usa con la cola vacía.
- `stop` descarta la actual (`ADMIN_STOP`); `pause` deja la entrada `PLAYING` y detiene la reserva anticipada. Con 5 fallos seguidos el estado deseado pasa a `PAUSED` y se avisa; `resume` borra el aviso.
- Reinicio: `QueueService.recover()` y, después, `resumeDelayMs` de espera antes de la primera carga.

