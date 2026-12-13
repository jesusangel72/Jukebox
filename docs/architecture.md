# Arquitectura — Jukebox colaborativa

Documento de referencia de la arquitectura. Documentos relacionados: [themes](themes.md), [voting-rules](voting-rules.md),
[api](api.md), [security](security.md) y [deployment](deployment.md).

## 1. Requisitos de compilación

| Elemento | Requisito | Nota |
|---|---|---|
| JDK | 17 o superior (p. ej. el JBR de Android Studio) | AGP 9 / Gradle 9 no funcionan con Java 8. Indicarlo con `JAVA_HOME` |
| Android SDK | `platforms/android-37` | `compileSdk 37` (Media3 1.11.1 exige ≥ 36); `targetSdk` 35 |
| Node / npm | Node `^20.19 \|\| >=22.12` | Requisito de Vite |
| Playwright | Chromium (`npx playwright install chromium`) | Solo para las pruebas E2E |
| Gradle | Wrapper incluido (`android/gradlew`) | No hace falta instalarlo |

Versiones usadas: AGP 9.4.1 · Gradle 9.8.1 · Kotlin 2.4.21 · KSP 2.3.12 · Room 2.8.5 (+ plugin) · sqlite-bundled 2.6.2 ·
Ktor 3.6.0 (motor CIO) · Media3 1.11.1 · kotlinx-serialization-json 1.11.0 · kotlinx-coroutines 1.11.0 · `jvmTarget 17` (sin
toolchain) · TypeScript 7.0.2 · Vite 8.3.4 · React 19.3.1 · Playwright 1.64.1.

Notas de compilación: Room no necesita `expect/actual` ni `@ConstructedBy` en un módulo JVM puro (resuelve por reflexión); en
`:app` el `sourceSet` de assets no admite `Provider`, por eso se usa `addStaticSourceDirectory`.

## 2. Principios

1. **Un único servidor de autoridad** (el teléfono). La web es un cliente tonto: pinta lo que dice el servidor y envía intenciones.
2. **El dominio es Kotlin puro y testeable en JVM.** Votos, cola, catálogo y temáticas no dependen de Android.
3. **SQLite es la fuente de verdad.** Lo que no está en la base de datos no sobrevive a un reinicio. Las invariantes críticas
   (una sola sesión activa, una sola canción sonando) se garantizan con restricciones SQL y transacciones, no solo con código.
4. **Calcular, no almacenar, lo derivado.** Puntuación efectiva y orden de la cola pendiente se calculan de los votos vigentes.
5. **Sin capas vacías.** Una interfaz solo existe si hay dos implementaciones reales (producción + fake de tests o proveedor futuro).

## 3. Decisiones de arquitectura (ADR resumidas)

**ADR-01 — Módulos Gradle: `:core` (JVM), `:app` (Android), `:dev-server` (JVM).**
- `:core`: dominio, Room, servicios, rutas Ktor y WebSocket. Sin dependencias de Android.
- `:app`: servicio en primer plano, escáner SAF, ExoPlayer, UI mínima del anfitrión, arranque del servidor.
- `:dev-server`: `main()` de escritorio que ensambla `:core` con un motor de audio simulado y una carpeta de música local.
  Permite ejecutar Playwright, pruebas de carga y de concurrencia **sin teléfono ni emulador**.
- El driver SQLite se inyecta por plataforma (`BundledSQLiteDriver` en JVM y Android), así el mismo código de Room corre en ambos.

**ADR-02 — Ktor con motor CIO** embebido en el servicio, escuchando solo en la interfaz Wi-Fi/hotspot + loopback, puerto 80 si el
sistema lo permite y 8080 si no. Netty funciona en Android pero es más pesado; CIO basta para decenas de clientes.

**ADR-03 — HTTP sin TLS en la LAN.** Un certificado autofirmado produce avisos en todos los móviles de clientes;
una CA pública no es posible sin Internet/dominio. Consecuencia y mitigaciones en [security.md](security.md).

**ADR-04 — Acceso a música por SAF** (`ACTION_OPEN_DOCUMENT_TREE`, permiso persistente) en lugar de MediaStore.
Admite tarjeta SD/USB y carpetas arbitrarias, y no exige `READ_MEDIA_AUDIO`. Coste: el recorrido es más lento
(mitigado con la ruta rápida uri+tamaño+mtime). El escáner se oculta tras `LibrarySource` (SAF real / directorio local).

**ADR-05 — La cola no es la playlist de Media3.** La base de datos manda; ExoPlayer solo recibe la canción actual. Media3 se usa
para el motor de audio y el foco de audio; **no** se usa `MediaSession`: sus controles de sistema (pantalla de bloqueo, Bluetooth)
permitirían saltar o retroceder fuera de la cola y de los votos. Coste: sin controles de sistema.

**ADR-06 — Un solo escritor.** Todas las mutaciones de dominio pasan por `DomainWriter` (un `Mutex` + transacción
`BEGIN IMMEDIATE`). Las lecturas son concurrentes (WAL). Las invariantes además llevan respaldo SQL (ver §6).

**ADR-07 — Tiempo inyectable (`Clock`)** en todo el dominio. Sin `System.currentTimeMillis()` en reglas; imprescindible para
probar cooldowns sin esperar 10 minutos.

**ADR-08 — Frontend: React + Vite + TypeScript**, una SPA con tres puntos de entrada (`/`, `/admin` y `/proximas`) y *code
splitting* para que la web pública no descargue el código de administración. Sin librería de estado: `fetch` + un hook de
WebSocket. Compilada y copiada a `assets/web` del APK; Ktor la sirve (funciona sin Internet).

**ADR-09 — Contratos:** los tipos de la API se definen como DTOs `kotlinx-serialization` en el servidor; la web los replica con
tipos TypeScript escritos a mano.

**ADR-10 — Proveedores de audio:** `AudioProvider` (resuelve y comprueba una pista → `Playable | Unavailable(reason)`) y
`PlayerEngine` (play/pause/stop/eventos). El dominio solo habla con estas dos.
Solo existe el proveedor `LOCAL`; ver [security.md §licencias](security.md#licencias-y-streaming).

## 4. Vista de componentes

```
 Móvil cliente (navegador)                     Teléfono anfitrión (Android)
┌───────────────────────────┐   HTTP/WS   ┌───────────────────────────────────────────────┐
│ SPA React (/, /admin,     │◄───────────►│ JukeboxService (servicio en primer plano)      │
│  /proximas)               │   Wi-Fi LAN │  ├─ Ktor CIO  (REST + WS + estáticos)          │
│  - sin lógica de negocio  │             │  │    └─ Auth / RateLimit / Errores estables    │
└───────────────────────────┘             │  ├─ Servicios de dominio (en :core)            │
                                          │  │    Library · Tags · Themes · Sessions        │
                                          │  │    Voting · Queue · Settings · Audit · Covers│
                                          │  ├─ DomainWriter ─► Room/SQLite (WAL)           │
                                          │  ├─ EventBus (Flow) ─► WebSocket hub            │
                                          │  └─ PlaybackController ─► PlayerEngine(ExoPlayer)│
                                          │        ▲ AudioProvider(LOCAL) ◄ LibrarySource(SAF)│
                                          └───────────────────────────────────────────────┘
```

Flujo de un voto: `POST /votes` → identificación del cliente por IP de origen → `VotingService.cast()` (una transacción: comprobar catálogo,
cooldown condicional, insertar voto (se acumula) e historial) → `EventBus.publish(votes/queue.updated)` → WS a todos los clientes.

Flujo de reproducción: `PlaybackController` escucha el fin de pista → `QueueService.reserveNext()` → `AudioProvider.resolve()` →
`PlayerEngine.play()` → transición `RESERVED→PLAYING` (transacción, consume votos) → evento `playback.updated`.

## 5. Estructura del repositorio

```
Jukebox/
  android/
    core/src/{main,test}/kotlin/app/jukebox/
        library/  tags/  themes/  voting/  queue/  settings/  admin/  covers/  metadata/  events/  errors/  time/
        persistence/   (Room: entidades, DAOs, DomainWriter, migraciones)
        server/        (Ktor: rutas, auth, límites, WS hub, DTOs)
        playback/      (PlaybackController, AudioProvider, PlayerEngine — interfaces y lógica, sin ExoPlayer)
    app/src/main/      (JukeboxService, ExoPlayerEngine, SafLibrarySource, UI anfitrión, manifest)
    dev-server/src/main/               (main() de escritorio con motor de audio simulado)
  web/
    src/{api,components,hooks,lib,pages,features/admin}/
    e2e/   (Playwright)
  docs/    architecture.md api.md voting-rules.md themes.md security.md deployment.md
  tools/   make_demo_music.py (MP3 de silencio con etiquetas ID3 para pruebas)
  README.md
```
`playback/` está en `:core` porque contiene la máquina de estados del reproductor, que debe probarse sin audio real; solo
`ExoPlayerEngine` vive en `:app`.

## 6. Modelo de datos (Room / SQLite)

Convenciones: **las columnas SQL se llaman como los campos Kotlin (camelCase: `lastVoteAt`)**, los nombres en snake_case de este documento son conceptuales; tiempos en epoch millis UTC (`INTEGER`); enums como `TEXT` con `CHECK`; `PRAGMA foreign_keys=ON`;
WAL; esquemas exportados (`exportSchema=true`) y migraciones explícitas (`MIGRATION_1_2`: tabla de portadas; `MIGRATION_2_3`: votos acumulables).

### Biblioteca y clasificación

**track** — `id` PK · `source` (`LOCAL`…) · `source_track_id` · `uri` (nullable, mutable) · `title` · `artist` · `album` ·
`duration_ms` · `track_number` · `release_year` (extraído) · `release_year_manual` (admin; gana sobre el extraído) ·
`search_text` (título+artista+álbum en minúsculas, sin acentos) · `size_bytes` · `file_mtime` · `available` ·
`unavailable_reason` · `missing_since` · `blocked` · `block_reason` · `play_fail_count` · `last_indexed_at` · `last_played_at` · `created_at`.
`UNIQUE(source, source_track_id)`; índices en `uri`, `available`, `search_text`.

- Para `LOCAL`, `source_track_id` = **huella**: `SHA-256(tamaño ‖ 64 KiB a mitad del archivo)`. Mover/renombrar el archivo conserva
  la huella → misma pista, solo cambia `uri`. Dos archivos idénticos → una pista (el duplicado se ignora y se informa).
- **Limitación conocida:** reescribir etiquetas ID3 puede cambiar el tamaño y, por tanto, la huella. Esa pista aparecería como
  “nueva + desaparecida”. Mitigación: la herramienta *Reparar referencias* sugiere candidatos por (título, artista, álbum,
  duración ±1 s) y fusiona (`relink`) conservando id, etiquetas, votos, cola e historial. Nunca se fusiona automáticamente.
- `blocked` y `available` son conceptos distintos: `available` lo deduce el sistema (archivo accesible/reproducible); `blocked` lo decide el administrador.
- Se separan `release_year` y `release_year_manual` para que reindexar nunca pise una corrección manual.

**tag** — `id` · `name` · `normalized_name` · `category` (`GENRE, DECADE, MOOD, ENERGY, DANCEABILITY, LANGUAGE, OCCASION, CUSTOM`) ·
`description` · `color` · `icon` · `active` · `merged_into_id` · `created_at`. `UNIQUE(category, normalized_name)`. Una etiqueta fusionada queda inactiva con `merged_into_id`.
Normalización: recortar, colapsar espacios, minúsculas y quitar acentos (`Romántica` = `romantica`). Desactivar una etiqueta no
borra asignaciones; deja de ofrecerse y las reglas que la usan se marcan como inválidas. *Combinar* (A→B) reasigna `track_tag`,
reescribe reglas y archiva A en una transacción.

**track_tag** — `PK(track_id, tag_id)` · `assigned_at` · `assignment_source` (`MANUAL, INFERRED, IMPORT`). Índice por `tag_id`.
`IMPORT` = etiquetas leídas del archivo; `INFERRED` = década desde el año o género desde una búsqueda de metadatos; `MANUAL` = las
pone el administrador y prevalece siempre. La reindexación no vuelve a inferir, así que ni pisa ni resucita etiquetas que el
administrador quitó; una nueva búsqueda de metadatos sustituye las `INFERRED` y conserva `IMPORT` y `MANUAL`.

### Temáticas y sesiones (detalle en [themes.md](themes.md))

**theme** — `id` · `name` (único normalizado) · `description` · `match_mode` (`ALL|ANY`) · `archived` · `created_at` · `updated_at`.
(“Activa” se divide en dos conceptos: `archived` en la temática y `music_session.status=ACTIVE` para la que suena.)

**theme_rule** — `id` · `theme_id` · `mode` (`INCLUDE|EXCLUDE`) · `type` (`TAG|YEAR_RANGE|ALL_LIBRARY`) · `tag_id` · `year_from` · `year_to` · `position`.
`CHECK` por tipo (TAG exige `tag_id`; YEAR_RANGE exige `year_from ≤ year_to`).

**theme_track_override** — `PK(theme_id, track_id)` · `action` (`INCLUDE|EXCLUDE`) · `created_at` · `created_by`.
La clave primaria impide solapar INCLUDE y EXCLUDE de la misma pista: cambiar de acción = *upsert*; retirar = borrar la fila.

**music_session** — `id` · `theme_id` (FK `RESTRICT`) · `status` (`ACTIVE|ENDED`) · `started_at` · `ended_at` · `end_reason` ·
`theme_name_snapshot` · `config_snapshot` (JSON: reglas, overrides y política de transición vigentes al activar/aplicar) · `catalog_version`.

**session_track** — `PK(music_session_id, track_id)` · `origin` (`RULE|INCLUDE`). Es el **catálogo votable materializado** de la sesión.

**app_state** — fila única: `active_music_session_id` (nullable, FK) · `player_desired_state` (`PLAYING|PAUSED|STOPPED`) · `epoch`.
La fila única garantiza “como máximo una sesión activa” sin índices parciales (Room no los valida).

### Votos y cola (detalle en [voting-rules.md](voting-rules.md))

**client** — `ip` (IPv4, PK) · `created_at` · `last_seen_at` · `last_vote_at`. Se crea en la primera petición desde esa IP. Identidad por IP, sin cookie (ver [voting-rules.md §1](voting-rules.md#1-identidad)).

**vote** (historial) — `id` · `music_session_id` · `client_ip` · `track_id` · `cast_at` · `idempotency_key` ·
`status` (`ACTIVE|SUPERSEDED|CONSUMED|VOIDED`) · `closed_at` · `closed_reason`. `UNIQUE(client_ip, idempotency_key)`.
Nunca se borra; solo se cierra.

**active_vote** (voto vigente) — `PK(vote_id)` · `music_session_id` · `client_ip` · `track_id` · `cast_at`. Índices `(music_session_id, track_id)` y `(music_session_id, client_ip)`.
Un cliente puede tener **varios** votos vigentes: se acumulan.

**Puntuación efectiva** — derivada: `COUNT(*)` de `active_vote` agrupado por pista, restringido a pistas que estén en
`session_track` y sean reproducibles (`available AND NOT blocked`). No se almacena.

**queue_entry** — `id` · `music_session_id` · `track_id` · `kind` (`VOTED|ADMIN|AUTOFILL`) · `lane` (`PRIORITY|END`, solo ADMIN) ·
`position` · `status` (`PENDING|RESERVED|PLAYING|PLAYED|SKIPPED|FAILED`) · `created_at` · `created_by` · `reserved_at` · `started_at` ·
`ended_at` · `end_reason` · `vote_count_at_start` · `error`. Solo las entradas ADMIN existen como `PENDING`; las de voto y
autorrelleno se materializan al **reservar**. Solo puede haber una `PLAYING`: la transición se hace con
`UPDATE … WHERE status='RESERVED' AND NOT EXISTS (SELECT 1 FROM queue_entry WHERE status='PLAYING')` y se comprueba el nº de filas.
Esta tabla es también el **historial de reproducción**.

### Portadas

**album_cover** — imagen (BLOB) con clave `artista|álbum` normalizados, origen (`MANUAL|EMBEDDED|ONLINE|NONE`) y fecha de búsqueda.
Una pista puede tener además una portada propia que anula la de su álbum. Ver §11.

### Operación

**settings** (fila única, JSON tipado y validado) · **admin_credential** (`password_hash`, `salt`, `iterations`) ·
**admin_session** (`token_hash`, `created_at`, `expires_at`, `last_used_at`) · **audit_log** (`id`, `at`, `actor`, `action`, `target`, `details`).

## 7. Disponibilidad: cinco conceptos, cinco lugares

| Concepto | Dónde se decide | Dónde vive |
|---|---|---|
| Existe en la biblioteca | indexador | fila `track` |
| Técnicamente reproducible | indexador + `AudioProvider` + fallos de reproducción | `track.available`, `unavailable_reason` (+ `blocked`) |
| Votable ahora | `session_track` ∩ reproducible ∩ reglas de repetición/estado | calculado en el servidor |
| En cola | `QueueService` | derivado de `active_vote` + `queue_entry` |
| Sonando | `PlaybackController` | `queue_entry.status=PLAYING` |

## 8. Servidor y acceso

- `Jukebox` es la raíz de composición. `DomainWriter` ejecuta cada mutación en una transacción `BEGIN IMMEDIATE` y publica los
  eventos solo tras el *commit*. `EventBus` tiene dos canales (público y administración), cada uno con su `seq` y un buzón acotado
  por suscriptor. `StateRegistry` sirve `GET /state` coherente (el `seq` se lee antes que las secciones).
- Errores estables (`ApiError` → sobre JSON) y límite de cuerpo de 64 KiB.
- Puerta común para todas las peticiones: solo IPv4 privada/loopback, `Origin` frente a `Host`, límite de tasa por IP (cubo de
  fichas) y registro del cliente como mucho una vez por minuto.
- Administración: alta con un código de un solo uso mostrado en el anfitrión, contraseña con PBKDF2-HMAC-SHA256 (210 000
  iteraciones), sesión con token de 256 bits guardado solo como SHA-256, caducidad de 12 h absolutas / 2 h de inactividad, freno de
  fuerza bruta (5 fallos/IP → 5 min; 30 globales → 1 min). Cambio de contraseña desde `/admin` (revoca las demás sesiones). El
  restablecimiento solo es posible desde el teléfono, nunca por HTTP. Cada acción se audita en la misma transacción que el cambio.
- Rutas: el alta y el login están en `/auth/*` y todo `/admin` queda protegido sin excepciones. En Ktor, `post("/admin/login")`
  junto a `route("/admin") { install(guard) }` comparte el nodo `admin` y heredaría el guard; por eso no se mezclan. Una prueba
  recorre el árbol de rutas y exige 401 en todas las de administración.
- WebSockets `/api/v1/ws` y `/api/v1/admin/ws` (cookie y `Origin` comprobados en el *upgrade*), con tope de conexiones por IP y total.
- `:app`: el servidor escucha en loopback + las IPv4 del Wi-Fi/hotspot. Comprueba las interfaces cada pocos segundos y solo se
  reenlaza cuando una lectura distinta se confirma dos veces seguidas, para que un parpadeo de red no tire el servidor. La pantalla
  del anfitrión muestra las URLs (como enlaces), un QR, el código de alta y el botón de restablecimiento.

## 9. Biblioteca

- Búsqueda con parámetros fijos (Room no admite SQL dinámico cómodo): hasta 4 términos normalizados (sin acentos ni apóstrofos,
  `%`/`_` literales). Filtro de etiquetas “OR dentro de la categoría, AND entre categorías” con `GROUP BY … HAVING COUNT(DISTINCT categoría)`.
- `LibraryIndexer`: ruta rápida (uri+tamaño+fecha), identidad por huella, detecta movido / duplicado / reescrito / nuevo / ilegible y
  marca desaparecidas sin borrar nada. **Dos salvaguardas:** fuente inaccesible ⇒ aborta sin cambios; fuente que devuelve 0 archivos
  habiendo pistas ⇒ aborta (`allowEmpty` para forzar). `release_year_manual` y `blocked` nunca los toca el escáner.
- `TagService` (crear, editar, activar/desactivar, fusionar; detecta duplicados por mayúsculas, acentos y espacios) y `TrackService`
  (búsqueda, edición, asignación en lote por ids o por filtro, desaparecidas con candidatos, `relink`, borrado de archivos).
- Metadatos en Internet (`MetadataFinder`, MusicBrainz): año y género por artista y título, en serie y a 1 petición/s. Detalle en
  [api.md §3](api.md#3-api-de-administración-cookie-de-sesión-admin).

## 10. Reproducción

- `PlayerEngine` (interfaz en `:core`: `play`, `pause`, `resume`, `stop`, `position` y un flujo de eventos `Started`/`Ended`/`Failed`
  con el id de la entrada como *token*, para descartar eventos de una carga anterior). Implementaciones: `ExoPlayerEngine` (`:app`,
  con foco de audio y `WAKE_MODE_LOCAL`), `SimulatedPlayerEngine` (`:dev-server`, sin audio) y un motor falso para pruebas.
- `PlaybackController`: **la base de datos manda**. Cada tick (250 ms) compara lo que tiene cargado el motor con lo que dice la cola
  y corrige (saltada, cancelada, sustituida por «ahora»). Ciclo: reservada → `engine.play` → `Started` → `queue.start` (PLAYING,
  consume votos) → `Ended` → `queue.finish` y la siguiente arranca en el mismo instante. Reserva la siguiente cuando faltan
  `reserveLeadMs`. Todo bajo un único `Mutex` (ticks, eventos del motor, órdenes).
- Fallos: error del motor o excepción al cargar → `queue.fail`; sin `Started` en `startTimeoutMs` → `START_TIMEOUT`; 2 fallos
  seguidos de una pista → `PLAY_ERROR`; **5 fallos seguidos → el reproductor pasa a `PAUSED` con aviso de administración**.
- Estado deseado persistido (`app_state.player_desired_state`). Activar una sesión con el reproductor `STOPPED` lo pone en
  `PLAYING`; una pausa explícita se respeta. `stop` descarta la canción actual (`SKIPPED/ADMIN_STOP`); `pause` no toca la cola.
- Reinicio: `queue.recover()` descarta lo que estaba sonando y el controlador espera `resumeDelayMs` antes de arrancar. Si el
  sistema pausa el audio (llamada, otra app con el foco), se reintenta `resume` cada `resumeDelayMs`.
- `:app`: `JukeboxService` es un servicio en primer plano de tipo `mediaPlayback` y mantiene `PARTIAL_WAKE_LOCK` + `WifiLock`
  (`WIFI_MODE_FULL_HIGH_PERF`, obsoleto desde Android 14 pero pensado para mantener el Wi-Fi con la pantalla apagada). La
  notificación muestra la canción.
- **Sin reproducción sin huecos (*gapless*).** ExoPlayer recibe una sola pista; la siguiente se carga al terminar la anterior. Si
  hiciera falta, el motor admite precargar con `ExoPlayer.addMediaItem` sin cambiar el controlador.

## 11. Portadas

- Prioridad: **MANUAL** (subida en administración) > **EMBEDDED** (dentro del archivo: jaudiotagger en el dev-server,
  `MediaMetadataRetriever.embeddedPicture` en Android) > **ONLINE** (iTunes Search API por canción y artista, miniatura 400 px) >
  **NONE** (buscada y no encontrada; se reintenta a los 30 días).
- Relleno en segundo plano (`CoverService`): al arrancar, tras cada escaneo, al cambiar ajustes y cada 10 min. Una consulta cada 3 s
  (límite de iTunes ≈ 20/min). Sin red no se anota «no existe»: se reintenta. Ajuste `coverAutoFetch` (activado por defecto).
- Seguridad: el tipo de imagen se decide por los bytes (no por `Content-Type`), ≤ 2 MiB, solo URLs `https` de `mzstatic.com`, sin
  seguir redirecciones; `X-Content-Type-Options: nosniff`. La subida es solo de administración.
- Los cambios llegan en vivo a la web con el evento `covers.updated`.

## 12. Web

- **Pública (`/`):** canción que suena con portada y barra de progreso, extrapolada con el reloj monótono (`performance.now()`) a
  partir de `serverTime`, así que no depende de que el móvil tenga bien la hora. Buscador, filtros por etiqueta, voto con puesto en
  la cola y cuenta atrás del intervalo.
- **Pantalla del local (`/proximas`):** pensada para un televisor: lo que suena (portada grande, título, artista, progreso), la cola
  (máx. 8 filas, «y N más») y un QR para votar. Siempre oscura, tipografía en `vh`, cursor oculto, sin nada que pulsar.
- **Administración (`/admin`):** Panel (reproductor, fiesta, cola, biblioteca, estado del servidor, auditoría paginada con nombres
  legibles), Discoteca, Etiquetas, Temáticas, Cola y Configuración. Una respuesta 401 en cualquier llamada devuelve al login.
- **Tiempo real:** WebSocket con reconexión; si cae, aviso y consulta del estado cada 10 s. Ante peticiones solapadas gana siempre
  la última, para que una respuesta vieja no pise a la nueva.
- **Accesibilidad:** enlace «Ir a las canciones», regiones con nombre, filtros como botones `aria-pressed`, regiones vivas separadas
  para éxito y error (la cuenta atrás no es región viva), objetivos táctiles ≥ 44 px, foco visible, modo oscuro
  (`prefers-color-scheme`), sin desplazamiento horizontal desde 320 px, tablas con desplazamiento accesible por teclado.

## 13. Decisiones de producto

1. **HTTP sin TLS** en la LAN (ADR-03); la contraseña de admin viaja en claro por la Wi-Fi. Se recomienda administrar desde el propio anfitrión o una Wi-Fi de administración.
2. **Cooldown por cliente y global** (no se reinicia al cambiar de temática), con *reembolso* cuando el voto se anula por decisión administrativa.
3. **Cola vacía ⇒ autorrelleno** del catálogo (respetando repeticiones) en lugar de silencio. Desactivable.
4. **Las canciones manuales no necesitan estar en el catálogo votable**, pero sí ser reproducibles y no estar bloqueadas; la UI avisa si están fuera del catálogo.
5. **Transición de temática:** la canción actual termina, los votos de la sesión anterior se anulan (con reembolso), las entradas manuales pendientes se **vacían** (opción “conservar” en el diálogo de confirmación).
6. **Cambios de temática ya activa** no afectan al catálogo en vivo hasta pulsar “Aplicar cambios” (se muestra el diff). Las exclusiones/inclusiones rápidas durante la sesión se escriben en la temática (permanente) y recalculan el catálogo.
7. **Votos acumulables:** cada voto aceptado suma y sigue vigente hasta que la pista suena o se anula. Con `voteIntervalMs = 0` no hay tope de votos por persona (solo el límite de tasa por IP).
8. **Streaming:** no se integra ninguno. Solo audio local. Los permisos de comunicación pública de la música son responsabilidad del local.

## 14. Riesgos técnicos y límites conocidos

| # | Riesgo | Impacto | Mitigación |
|---|---|---|---|
| R1 | Android 15 prohíbe iniciar un servicio `mediaPlayback` desde `BOOT_COMPLETED` | Sin autoarranque tras reinicio | El anfitrión abre la app una vez tras reiniciar (o modo kiosco/launcher) |
| R2 | Ahorro de batería/Doze mata el servicio con pantalla apagada | Música se corta | Servicio en primer plano `mediaPlayback`, `PARTIAL_WAKE_LOCK`, `WifiLock`, exención de optimización de batería |
| R3 | Android/iOS abandonan un Wi-Fi “sin Internet” o muestran portal cautivo | Clientes no conectan | Router con salida real a Internet (no se usa), o desactivar “cambio automático” |
| R4 | Descubrimiento de la dirección (`.local` no es fiable en Android) | Clientes no encuentran la web | IP fija por reserva DHCP + **QR** en pantalla/cartel |
| R5 | Soporte de formatos (FLAC, M4A, OGG) varía por dispositivo | Pistas no reproducibles | ExoPlayer cubre MP3/AAC/FLAC/OGG/WAV; `FAILED` + marcar no disponible tras fallos repetidos |
| R6 | Soporte extraíble (SD/USB) desmontado ⇒ todo “desaparecido” | Biblioteca vaciada | El escaneo **aborta** si la raíz no es accesible; nunca marca no disponible en un escaneo incompleto |
| R7 | Biblioteca grande (50 000 pistas): primer escaneo lento, memoria | Arranque lento | Escaneo incremental en lotes, ruta rápida uri+tamaño+mtime, progreso visible, índices; FTS5 si `LIKE` se queda corto |
| R8 | Cambio de IP/red del anfitrión con el servidor ya enlazado | Servidor inaccesible | Reenlazar al cambiar la red y mostrar IP/QR actualizado |
| R9 | Identidad por IP: cambia al renovar DHCP o rotar MAC aleatoria, se comparte tras NAT, evadible con IP estática manual | Votos de más o cooldown injusto | DHCP con concesión larga, sin repetidores NAT, solo IPv4, enlace IP-MAC en el router (opcional); límites globales ([security.md](security.md)) |
| R10 | Licencias de música | Legal | Ver [security.md](security.md#licencias-y-streaming); no se integra streaming |

Límites conocidos:
- La cola pública anuncia por adelantado canciones de autorrelleno; es una **vista previa calculada**: si el administrador cambia
  reglas de repetición o bloquea una pista entre el anuncio y la reserva, puede sonar otra.
- Portadas: una sola fuente en línea (iTunes), sin miniaturas reducidas, y un recopilatorio con artistas distintos genera una
  portada por artista.
- No se atiende el cambio de ruta de audio (auriculares desenchufados).
- Sin confirmación antes de votar: un toque erróneo gasta el intervalo.
