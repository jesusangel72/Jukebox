# Seguridad, abuso y licencias

## 1. Modelo de amenazas

Entorno: Wi-Fi local dedicada de un local público. Los atacantes plausibles son clientes curiosos o molestos conectados a esa Wi-Fi,
no atacantes remotos (el servidor no se expone a Internet). Se asume que el anfitrión (teléfono) está físicamente controlado por el local.

| Amenaza | Medida |
|---|---|
| Cliente invoca endpoints admin | Autenticación y autorización en servidor para todo `/admin/**`; test automático que recorre el router |
| Robo del token de admin por la Wi-Fi (HTTP sin TLS) | Ver §3: administrar desde el anfitrión o Wi-Fi de administración; sesión corta |
| Fuerza bruta de la contraseña | PBKDF2-HMAC-SHA256 (≥ 210 000 iteraciones, sal por instalación), *backoff* progresivo por IP y global, bloqueo temporal, mensaje genérico |
| CSRF contra el admin | Cookie `SameSite=Strict`, `Origin`/`Host` validados en escrituras y en el *upgrade* WS, solo `application/json` |
| XSS | React escapa por defecto; sin `dangerouslySetInnerHTML`; `Content-Security-Policy: default-src 'self'; img-src 'self' data:`; metadatos de archivos tratados como texto no confiable |
| Inyección SQL | Solo consultas parametrizadas de Room; la búsqueda escapa `%`/`_` |
| Votos masivos (cambiar de IP, scripts) | §5 |
| Abuso de recursos (peticiones, WS, cuerpos grandes) | Cuerpo ≤ 64 KiB, `pageSize` ≤ 50, límites de tasa por IP y globales, tope de conexiones WS |
| Servidor accesible desde datos móviles/hotspot ajeno | El servidor se enlaza solo a la dirección de la interfaz Wi-Fi/hotspot y a loopback, se reenlaza con `NetworkCallback`; se rechazan orígenes que no sean IPv4 privadas (RFC 1918); el servidor no escucha en IPv6. Se recomienda desactivar datos móviles |
| Pérdida de datos por corrupción/escritura concurrente | Un solo escritor, transacciones, WAL, claves/`CHECK` en SQL |
| Fuga de secretos | Contraseñas solo como hash; tokens de sesión solo como SHA-256 en BD; los registros no incluyen cookies, contraseñas ni cuerpos de `/admin/login`; nada embebido en el código ni en el APK |

## 2. Autenticación de administración

La identidad del *votante* es la IP (ver §5); la *autenticación del administrador* sí usa cookie de sesión, porque es una credencial y no un identificador de cliente.

1. **Alta inicial:** al primer arranque el anfitrión muestra un código de 8 dígitos de un solo uso; `POST /auth/setup` solo funciona con ese código (vigente
   mientras no haya contraseña o tras “Restablecer” en el anfitrión) (el acceso físico es la raíz de confianza). Contraseña ≥ 10 caracteres.
2. **Login:** `POST /auth/login` → cookie `admin_session` (`HttpOnly; SameSite=Strict; Path=/`), 256 bits, almacenada como hash. Caducidad: 12 h absolutas, 2 h por inactividad. `logout` la revoca.
3. **Recuperación:** desde la pantalla del anfitrión (“Restablecer contraseña”), que vuelve a generar un código de alta. No hay recuperación remota.
4. **Autorización:** un único rol (administrador). Un middleware de Ktor protege el prefijo `/admin`; no hay rutas administrativas fuera de él.
5. **Auditoría:** `audit_log` registra operaciones administrativas relevantes (quién, cuándo, qué), incluidos inicios de sesión fallidos agregados.

## 3. Limitación: HTTP sin TLS

Sin Internet ni dominio no existe un certificado de confianza para una IP privada; uno autofirmado muestra una advertencia a cada
cliente. En HTTP, quien esté en la misma Wi-Fi puede capturar la cookie o la contraseña del administrador. Mitigaciones:
- Administrar **desde el propio teléfono anfitrión** (`http://127.0.0.1:8080/admin`, trayecto que no sale por la Wi-Fi) — recomendado.
- O usar una segunda red/SSID de administración protegida y no accesible para clientes (aislamiento de clientes AP en la red pública).
- Activar **aislamiento de clientes (AP isolation)** en la Wi-Fi pública: los clientes solo ven el servidor, no se ven entre sí, lo que impide capturas entre pares.

## 4. Seguridad en Android

- `foregroundServiceType="mediaPlayback"`, permisos `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`, `WAKE_LOCK`; `usesCleartextTraffic` solo para la propia LAN (el servidor *escucha*; la app no consume HTTP externo).
- Acceso a la música únicamente por la carpeta elegida mediante SAF (permiso persistente); no se piden permisos amplios de almacenamiento.
- Base de datos en almacenamiento interno privado de la app; `allowBackup="false"` para no extraer credenciales.
- Servidor sin *directory listing*; los estáticos salen de `assets`, sin rutas derivadas del usuario (anti *path traversal*).

## 5. Abuso de la interfaz pública

La identidad del votante es su **IPv4 de origen**. No identifica a una persona ni a un dispositivo: una IP nueva (reconexión con otra
concesión DHCP, MAC aleatoria rotada, IP estática manual) equivale a un votante nuevo, y varias personas tras una misma IP (NAT de un
repetidor, teléfono compartiendo conexión) comparten voto. No se presenta como “un voto por persona”. Medidas de contención, sin falsa garantía:
- Límite de votos aceptados por IP/min (p. ej. 6) y de **IPs nuevas distintas por minuto** (frena a quien cambia de IP en bucle), configurables.
- Límite global de votos aceptados por minuto (corta ráfagas automatizadas).
- `maxPendingTracks` y repeticiones acotan el daño de una avalancha de votos distribuida.
- El administrador puede ver el resumen de votos, anular votos de una pista, bloquearla o reiniciar cooldowns.
- El acceso a la Wi-Fi del local es el control principal: contraseña Wi-Fi que se cambia por evento, o (futuro) un QR con token rotatorio requerido para votar.

## Licencias y streaming

**Audio local (lo implementado).** La app reproduce archivos que el local posee. La reproducción en un establecimiento público es
comunicación pública de obras y grabaciones y exige las licencias de las entidades de gestión que correspondan (en España, p. ej.
SGAE y AGEDI/AIE). Esto es una obligación del local, no del software, y escapa a este análisis técnico: se recomienda consulta
con la entidad correspondiente o asesoría legal. No se incluye música con la aplicación.

**Streaming (no se integra).** No se da por hecho que ninguna suscripción de consumo permita reproducción pública comercial ni
control desde una app propia. Antes de integrar un proveedor habría que, **para ese proveedor concreto**: identificarlo; leer sus
condiciones de uso y licencia de API; comprobar por escrito que autorizan el uso comercial/público y la reproducción controlada por
una aplicación de terceros; documentar limitaciones técnicas (necesidad de Internet, DRM, SDK obligatorio, límites de tasa) y
contractuales; no eludir DRM ni descargar contenido. Esa verificación **no se ha realizado**; hasta entonces
`AudioProvider` solo tiene la implementación `LOCAL`. Un proveedor de música para negocios con API abierta sería el único candidato
razonable, y requeriría confirmación del titular del proyecto antes de empezar.
