# API REST y eventos WebSocket (v1)

Base: `/api/v1`. JSON UTF-8. Mismo origen que la web (sin CORS). Tiempos en epoch millis UTC. El servidor incluye `serverTime`
en `/session` y `/state` para que el cliente calcule cuentas atrás sin fiarse de su reloj.

Los endpoints de administración cuelgan de `/admin/…`; el catálogo público es `/sessions/current/tracks` (la biblioteca completa
**no** es pública); `GET /state` da una instantánea coherente para la reconexión.

## 1. Convenciones

**Errores** (siempre este formato, código estable en `error.code`, mensaje solo informativo):
```json
{ "error": { "code": "COOLDOWN_ACTIVE", "message": "Podrás votar de nuevo en 7 min", "retryAfterMs": 421000, "details": {} } }
```

| HTTP | Códigos |
|---|---|
| 400 | `BAD_REQUEST`, `VALIDATION_ERROR` (con `details.fields`) |
| 401 | `UNAUTHENTICATED` |
| 401 | `UNAUTHENTICATED`, `INVALID_CREDENTIALS` (contraseña o código de alta incorrectos) |
| 403 | `FORBIDDEN`, `ORIGIN_NOT_ALLOWED`, `NETWORK_NOT_ALLOWED` (IP no IPv4 privada/loopback) |
| 404 | `NOT_FOUND` |
| 409 | `SESSION_INACTIVE`, `TRACK_NOT_VOTABLE`, `TRACK_UNAVAILABLE`, `TRACK_LOCKED`, `TRACK_RECENTLY_PLAYED`, `ARTIST_RECENTLY_PLAYED`, `QUEUE_FULL`, `PREVIEW_STALE`, `CONFLICT`, `THEME_CATALOG_EMPTY`, `THEME_DUPLICATE`, `THEME_ARCHIVED`, `THEME_NOT_ACTIVE`, `TAG_DUPLICATE`, `TAG_MERGED`, `SCAN_IN_PROGRESS`, `NO_LIBRARY_SOURCE`, `NOT_MISSING` |
| 413 | `PAYLOAD_TOO_LARGE` (cuerpo > 64 KiB) |
| 429 | `COOLDOWN_ACTIVE`, `RATE_LIMITED` (ambos con `Retry-After`) |
| 500/503 | `INTERNAL`, `SERVER_STARTING` |

**Paginación:** `?page=0&pageSize=30` (máx. 50 público / 200 admin) → `{ items, page, pageSize, total }`.
**Concurrencia optimista (admin):** los `PUT` de temática/etiqueta/ajustes aceptan `If-Match: <version>`; discrepancia → 409 `CONFLICT`.
**Idempotencia:** `POST /votes` acepta `Idempotency-Key` (UUID por intento del usuario, único por IP); reintentos devuelven la respuesta original.
**Escrituras:** el cuerpo debe ser JSON (salvo la subida de portadas, que es binaria y admite 2 MiB; el resto sigue en 64 KiB) (si no, `400 BAD_REQUEST`). Si llega `Origin`, debe coincidir con `Host` (defensa CSRF y de WebSocket entre sitios; ver [security.md](security.md)). Todas las rutas `/api/*` pasan por una puerta común: red permitida → `Origin` → límite de tasa por IP (60 de ráfaga, 5/s; el anfitrión en loopback queda exento).

## 2. API pública (cliente identificado por su IPv4 de origen; sin cookie)

| Método y ruta | Descripción |
|---|---|
| `GET /state` | Instantánea coherente: `{ seq, epoch, session, playback, queue }` |
| `GET /session` | `{ serverTime, musicSession:{id,themeName,description?,startedAt}\|null, client:{ cooldown:{intervalMs,remainingMs}, votes:[{trackId,count}] }, ui:{ showScores, filterCategories[] } }`. `remainingMs` lo calcula el servidor; el móvil solo lo cuenta hacia atrás |
| `GET /sessions/current` | `{ musicSession:{id,themeName,description?,startedAt}\|null, catalogVersion }`; nunca reglas ni biblioteca. El mismo objeto es la sección `session` de `GET /state`. |
| `GET /sessions/current/tracks?q=&tag=&tag=&page=&pageSize=` | Catálogo votable paginado (409 `SESSION_INACTIVE` sin fiesta). Cada item: `{ id,title,artist,album,durationMs,year,tags[], voteState, score? }` con `myVotes?` (tus votos vigentes en la pista) y `voteState ∈ VOTABLE, QUEUED, MY_VOTE (informativo: se puede votar otra vez), CURRENT, NEXT, RECENTLY_PLAYED, ARTIST_COOLDOWN, QUEUE_FULL`, calculado **para el cliente que pregunta** con la misma función que decide el voto. Filtros: dentro de una categoría OR, entre categorías AND |
| `GET /tracks/{id}` | *No implementado* (el catálogo ya devuelve lo necesario) |
| `GET /tags` | Lista `[{ id, name, category, color?, icon?, trackCount }]` de etiquetas activas de las categorías de `ui.filterCategories`, con el recuento dentro del **catálogo votable actual** (solo las que tienen alguna pista), ordenadas por categoría y nombre. 409 `SESSION_INACTIVE` sin fiesta. Para filtrar: `tag=<id>` en `/sessions/current/tracks` |
| `GET /playback` | `{ status, desired, track?, positionMs, durationMs, serverTime }` con `status ∈ STOPPED, PAUSED, IDLE, LOADING, PLAYING, INTERRUPTED`. La posición es la del instante `serverTime`; el cliente la extrapola. Sin ids de entrada ni avisos |
| `GET /queue` | `{ current, next, pending[], pendingTotal, serverTime }`; máx. 50 pendientes. Elemento: `{ track:{id,title,artist,album,durationMs,year?}, kind, score?, position?, startedAt?, delayed? }`. `score` solo si `showScores` (el servidor lo omite, no lo oculta la web); `kind` ADMIN se muestra como VOTED si `showAdminBadge=false`; `delayed` = votada que ahora no puede sonar por repetición. Sin ids internos. **Vista previa:** con el autorrelleno activado y menos de 5 pendientes se añaden al final elementos `kind: "AUTOFILL"` (sin `score`) hasta llegar a 5. No son entradas guardadas: los votos y las manuales pasan por delante y la reserva real elige con la misma función, así que suena lo anunciado (salvo que cambien las reglas de repetición entre tanto). Guardar ajustes republica `queue.updated` |
| `GET /themes`, `GET /themes/{id}` | *No implementado*: no existe el concepto de temática «publicada»; el nombre de la fiesta viene en `/session` |
| `GET /cover/{trackId}` | Portada del álbum de la pista (JPEG/PNG/WebP) con `ETag` y `Cache-Control: no-cache` (el navegador revalida siempre). 404 si no hay. Pública para cualquier id de pista: una portada no es dato sensible |
| `POST /votes` | `{ trackId }` (+ cabecera opcional `Idempotency-Key`, ≤ 64 car.) → `200 { trackId, castAt, cooldown:{intervalMs,remainingMs}, score?, position?, replayed }` (`position` 0 = la siguiente) o error del §1. Orden de comprobación en [voting-rules.md §3](voting-rules.md). `COOLDOWN_ACTIVE` = 429 con `retryAfterMs` y `Retry-After` |

## 3. API de administración (cookie de sesión admin)

Todas bajo `/admin`; el servidor responde `401` sin sesión y `403` si el `Origin` no coincide. Un test recorre el router completo
y falla si alguna ruta `/admin/**` es accesible sin credenciales.

| Área | Rutas |
|---|---|
| Auth | `POST /admin/password` `{current, password}` → 204 (cambia la contraseña con la sesión abierta; revoca las demás sesiones; 403 `WRONG_PASSWORD` si la actual no coincide —no 401, que devolvería la interfaz al login—; 400 si la nueva tiene menos de 10 caracteres) · `GET /admin/backup` → copia consistente de toda la base de datos SQLite (`VACUUM INTO`, descarga `jukebox-AAAAMMDD-HHMM.db`; incluye el hash de la contraseña) · `POST /auth/setup` (código de la pantalla del anfitrión + contraseña) · `POST /auth/login` · `POST /admin/logout` · `GET /admin/me`. **Setup y login viven en `/auth/*` y no en `/admin/*`** para que *todo* `/admin` esté tras el guard sin excepciones (Ktor reutiliza el nodo `admin` del árbol de rutas) |
| Estado | `GET /admin/status` (uptime, epoch, BD, conexiones WS —`connections.publicIps` = IPs distintas con WebSocket público: muchas conexiones y una sola IP indican NAT—) · `GET /admin/state` (instantánea con secuencia del canal admin) · `GET /admin/audit?page=&pageSize=` |
| Biblioteca | `GET /admin/tracks?q=&tag=&tag=&available=&blocked=&page=&pageSize=` (varias `tag`: OR dentro de una categoría, AND entre categorías) · `GET/PATCH /admin/tracks/{id}` (`releaseYearManual`, `clearReleaseYear`, `blocked`, `blockReason`, `title`, `renameFile`: con un `title` distinto, renombra también el archivo sustituyendo el título en su nombre y conservando extensión; 409 `RENAME_FAILED` / `FILE_MISSING` / `SCAN_IN_PROGRESS` / `NO_LIBRARY_SOURCE`) · `POST /admin/tracks/batch/tags` con `trackIds[]` o `filter:{q,tagIds,available,blocked}` más `add[]`/`remove[]` → `{affected}` (atómico; máx. 50 000 pistas) · `POST /admin/tracks/batch/delete-files` `{trackIds[], alsoDeleteFromDatabase?}` → `{deleted, absent, failed, dbDeleted, playing}` (borra los **archivos** del almacenamiento; por defecto las pistas quedan desaparecidas conservando etiquetas e historial; con `alsoDeleteFromDatabase:true` se eliminan de la base de datos con sus etiquetas, votos e historial y quedan registradas como `TRACKS_DELETED` en la auditoría; las pistas sonando o reservadas no se tocan y se cuentan en `playing`; valida el lote antes de tocar nada; 409 `SCAN_IN_PROGRESS` / `NO_LIBRARY_SOURCE`) · `POST /admin/tracks/batch/delete-from-database` `{trackIds[]}` → `{deleted, playing}` (borra de la base de datos pistas **desaparecidas** (`FILE_MISSING`) sin tocar el almacenamiento, con sus etiquetas, votos e historial; rechaza pistas disponibles —el escaneo las recrearía— y las activas en la cola, contadas en `playing`; 400 si alguna no está desaparecida; 409 `SCAN_IN_PROGRESS`) · `GET /admin/library` (carpeta y recuentos) · `POST /admin/library/scan` `{allowEmpty?}` → 202 con `state=RUNNING` (409 `SCAN_IN_PROGRESS` / `NO_LIBRARY_SOURCE`) · `GET /admin/library/scan` (progreso) · `GET /admin/library/missing` (desaparecidas + candidatos) · `POST /admin/tracks/{id}/relink` `{toTrackId}`. · `POST /admin/tracks/{id}/metadata` → `{found, year, genres, tagsAdded, track}` (busca la canción en MusicBrainz por artista y título, toma el año más antiguo entre la **grabación original** (una segunda búsqueda acotada a publicaciones anteriores a 2000 esquiva los duplicados con fecha de reedición o recopilatorio) y el **grupo de ediciones con el título de la canción** (el sencillo o el álbum original) y pone la etiqueta de **década** de ese año y hasta 3 de **género** como `INFERRED` (repetir la búsqueda sustituye década y géneros de una búsqueda anterior; las del archivo, `IMPORT`, y las manuales no se tocan); 409 `METADATA_LOOKUP_DISABLED` si el anfitrión no tiene buscador, 502 `METADATA_LOOKUP_FAILED` si Internet falla) · `POST /admin/tracks/batch/metadata` `{trackIds[]|filter}` → 202 `{state,total,processed,tagged,notFound,errors}` (la misma búsqueda para la selección **en segundo plano y en serie**: espera a que termine cada pista y respeta el límite de MusicBrainz de 1 petición/s también dentro de cada pista (búsqueda de la grabación, búsqueda acotada a publicaciones antiguas, búsqueda del grupo de ediciones y consulta de sus géneros); 400 si son más de 500 pistas; 409 `METADATA_BATCH_IN_PROGRESS` si ya hay una en curso / `METADATA_LOOKUP_DISABLED`) · `GET /admin/tracks/batch/metadata` (progreso de la última: `IDLE` | `RUNNING` | `DONE`) La carpeta de música **no** se cambia por HTTP: la elige el anfitrión (SAF) |
| Etiquetas | `GET/POST /admin/tags` (con `trackCount`) · `PUT /admin/tags/{id}` (nombre, descripción, color, icono; la categoría no cambia) · `POST /admin/tags/{id}/deactivate` · `…/activate` · `POST /admin/tags/{id}/merge` `{intoTagId}` (misma categoría; devuelve `{moved}`) · `GET /admin/tag-categories` |
| Temáticas | `GET /admin/themes` (resumen: reglas, excepciones, `active`, `votable` = canciones votables hoy, `null` en las archivadas) · `POST /admin/themes` `{name, description?, matchMode?, rules?}` → 201 · `GET/PUT /admin/themes/{id}` (`PUT`: nombre, descripción, `matchMode`) · `POST …/duplicate` `{name?}` · `POST …/archive` / `…/unarchive` · `PUT …/rules` `{rules:[{mode,type,tagId?,yearFrom?,yearTo?}]}` (sustituye todas; atómico) · `PUT …/overrides/{trackId}` `{action:INCLUDE\|EXCLUDE}` y `DELETE …/overrides/{trackId}`, ambos con `?apply=true` para recalcular además la sesión en marcha en la misma transacción (409 `THEME_NOT_ACTIVE` si no es su temática) · `GET …/preview?view=&page=&pageSize=` → `{ total, selected, breakdown:{rule,include}, discarded:{EXCLUDED_MANUAL,EXCLUDED_RULE,UNAVAILABLE,BLOCKED}, warnings[], previewHash, view, items:Page<{track,origin,discard?}> }` con `view = VOTABLE \| EXCLUDED_MANUAL \| EXCLUDED_RULE \| UNAVAILABLE \| BLOCKED` |
| Sesión | `POST /admin/sessions/activate` `{ themeId, previewHash, transition:{ current:FINISH_CURRENT\|SKIP_NOW, adminEntries:CLEAR\|KEEP } }` → la sesión (409 `THEME_CATALOG_EMPTY`, `THEME_DUPLICATE`, `THEME_ARCHIVED`, `THEME_NOT_ACTIVE`, `PREVIEW_STALE`, `THEME_ARCHIVED`) · `GET /admin/sessions/current` → `{ session\|null, pending?:{added,removed,addedTracks[],removedTracks[],previewHash,warnings[]} }` (los *cambios sin aplicar* van aquí, no en una ruta aparte) · `POST /admin/sessions/current/apply` `{ previewHash? }` (409 `PREVIEW_STALE` / `THEME_CATALOG_EMPTY` / `SESSION_INACTIVE`) · `POST /admin/sessions/end` `{transition?}` · `GET /admin/sessions?page=&pageSize=` (historial) |
| Cola | `GET /admin/queue` → `{ state (con entryId, lane, outsideCatalog), history[] }` · `POST /admin/queue` `{ trackId, mode: END\|PRIORITY\|NOW, confirm? }` → 201 `{entryId}` (`NOW` sin `confirm` → 400 `CONFIRMATION_REQUIRED`; 409 `SESSION_INACTIVE`, `TRACK_UNAVAILABLE`, `ADMIN_QUEUE_FULL`) · `DELETE /admin/queue/{entryId}` (solo manuales no sonadas; 409 `NOT_REMOVABLE`) · `POST /admin/queue/{id}/move` `{direction:UP\|DOWN}` (409 `NOT_MOVABLE`) · `GET /admin/tracks/{id}/playability` → `{playable, reasons[]}`. Bloquear/desbloquear una pista se hace con `PATCH /admin/tracks/{id}` `{blocked, blockReason}` (anula sus votos con reembolso y cancela su reserva) |
| Reproductor | `GET /admin/playback` (igual que el público + `entryId` y `alert`) · `POST /admin/playback/skip` (salta la actual y arranca la siguiente) · `…/pause` (la cola no cambia) · `…/resume` (también borra el aviso) · `…/stop` (descarta la actual, `SKIPPED/ADMIN_STOP`; la siguiente queda reservada). Todas 204 |
| Portadas | `GET /admin/covers` → `{albums, withCover, notFound, pending, running, onlineEnabled}` · `GET /admin/covers/missing` → `[{trackId, artist, album, title, pending}]` (álbumes sin portada, con una pista cualquiera para gestionarlos) · `POST /admin/covers/fetch` (despierta el relleno; 202) · `POST /admin/covers/refresh` (vuelve a buscar la portada de los álbumes y canciones sueltas sin ella, incluidos los «sin encontrar»; los que ya la tienen no se tocan; 202) · `PUT /admin/tracks/{id}/cover` (cuerpo = bytes de la imagen, ≤ 2 MiB, tipo detectado por los bytes; 400 `VALIDATION_ERROR` si no es JPEG/PNG/WebP o la pista no tiene álbum) · `DELETE /admin/tracks/{id}/cover` (queda «sin portada»: el relleno automático no la repone) · `POST /admin/tracks/{id}/cover/fetch` → `{found}` (409 `COVER_LOOKUP_DISABLED`, 502 `COVER_LOOKUP_FAILED`). La portada es del **álbum** (artista+álbum normalizados): vale para todas sus pistas. Las tres operaciones aceptan `?trackOnly=1` para fijarla **solo en esa pista** (anula la del álbum; «Quitar» con `trackOnly=1` elimina la anulación y vuelve a verse la del álbum) |
| Ajustes | `GET/PUT /admin/settings` (objeto completo; rangos validados en el servidor → 400 `VALIDATION_ERROR`; los cambios se auditan con el diff y se aplican a las comprobaciones siguientes) |
| Votos | *No implementado*: `reset-cooldowns` y `votes/summary` quedan fuera (el reembolso ocurre solo al anular votos) |

## 4. WebSocket

Dos canales: `GET /api/v1/ws` (público) y `GET /api/v1/admin/ws` (cookie admin comprobada en el *upgrade*; `Origin` validado).
Solo texto JSON. El canal público **nunca** recibe datos administrativos.

Envoltorio: `{ "v":1, "type":"queue.updated", "epoch":"<id arranque>", "seq":1234, "ts":..., "data":{…} }`

| Tipo | `data` | Canal |
|---|---|---|
| `hello` | `{ epoch, seq, heartbeatMs }` al conectar | ambos |
| `playback.updated` | estado de `GET /playback` (público). Se emite al cambiar de estado o de pista, **no** por cada tick de posición | ambos |
| `admin.status.updated` | `{ alert }`: la reproducción se pausó por 5 fallos seguidos | solo administración |
| `queue.updated` | estado completo de `GET /queue` (≤ 50). Varios cambios en una transacción se fusionan en un único evento | ambos |
| `votes.updated` | `{ scores:{ trackId: n } }` de todas las pistas con votos vigentes; con `showScores=false` solo `{ hidden:true }`. También avisa de que el cooldown de alguien pudo reembolsarse | ambos |
| `theme.updated` | `{ name, description }` | ambos |
| `session.updated` | `{ musicSession \| null, catalogVersion }` | ambos |
| `catalog.updated` | `{ catalogVersion, total, added, removed }` (nunca la lista; el cliente re-pide las páginas visibles) | ambos |
| `admin.status.updated` | estado de `/admin/status` | solo admin |
| `covers.updated` | `{}`: alguna portada cambió; el cliente vuelve a pedir las imágenes visibles (`?v=` nuevo) | ambos |
| `library.updated`, `tags.updated`, `themes.updated` | `{}` (invalidación: refrescar listas) | solo admin |
| `settings.updated` | `{ showScores, voteIntervalMs }` (el cliente vuelve a pedir `/session`) | ambos |
| `library.scan.updated` | progreso del escaneo (`state`, `processed`, `total`, contadores) | solo admin |

Contratos: DTOs `kotlinx-serialization` con `@Serializable` sellado por `type`; la web usa una unión discriminada en TypeScript
(`web/src/types/events.ts`); un campo desconocido se ignora, un `type` desconocido se descarta con aviso en consola (compatibilidad hacia delante).

**Orden y huecos.** `seq` crece monótonamente en cada publicación dentro de un `epoch` (se regenera en cada arranque del servidor).
Hay **dos secuencias independientes** (canal público y canal admin; el admin recibe también los eventos públicos) para que un cliente público nunca vea huecos por eventos que no recibe. Si el cliente observa `seq` no contiguo, o un `epoch` distinto en el `hello`, descarta su estado y pide `GET /state`
(+ re-pide las páginas visibles de pistas). No hay reproducción de eventos perdidos: la instantánea es más sencilla y robusta.

**Reconexión (cliente).** *Backoff* exponencial con *jitter* 1 s → 30 s; al volver `visibilitychange` visible reconecta de inmediato;
tras reconectar siempre `GET /state`. Si el WS cae, la web degrada a *polling* de `/state` cada 10 s y muestra “reconectando…”.

**Servidor.** `ping` Ktor cada 15 s, cierre a los 30 s sin pong. Cada conexión tiene un buzón acotado (64 mensajes): si se llena
(cliente lento) se cierra y el cliente resincroniza. Dentro de una transacción solo se publica el último `votes.updated`/`queue.updated` (son estados completos), antes de asignar `seq`, para no provocar huecos falsos.
Límite de 8 conexiones por IP y 200 en total (configurable).

**Rendimiento.** Las mutaciones publican **después del *commit*** y solo deltas pequeños; nada del tamaño de la biblioteca viaja por WS.
