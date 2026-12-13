# Despliegue y operación

## 1. Hardware y red

- **Anfitrión:** teléfono Android 8.0+ (minSdk 26) dedicado, **siempre enchufado** y con la batería configurada para limitar la carga si el fabricante lo permite.
- **Red:** router Wi-Fi independiente para clientes, con DHCP y **reserva de IP fija** para el anfitrión, **aislamiento de clientes** activado y contraseña Wi-Fi propia. El anfitrión no se expone a Internet.
- **Identidad por IP (requisitos de red):** concesión DHCP **larga** (≥ 24 h) para que un teléfono conserve su IP; **un solo router/AP sin repetidores con NAT** (si no, todos los clientes parecen una sola IP y compartirían voto); servidor solo IPv4 (desactivar IPv6 en la LAN de clientes si el router lo reparte); opcional: enlace IP-MAC (DHCP estático/ARP binding) y bloquear IP estática en el router si lo permite.
- **Acceso de clientes:** QR en cartel/pantalla con `http://<ip-fija>:8080`. mDNS (`jukebox.local`) solo como complemento: Android no lo resuelve de forma fiable.
- Aviso de portal cautivo: algunos teléfonos abandonan un Wi-Fi sin salida a Internet. Si ocurre, usar un router con uplink real (el servidor no lo necesita) o indicar a los clientes que mantengan la conexión.

## 2. Preparación del anfitrión (checklist)

1. Instalar el APK; conceder notificaciones; aceptar la exclusión de optimización de batería.
2. Elegir la carpeta de música (SAF) → primer escaneo con progreso.
3. Anotar el código de alta que muestra la app y fijar la contraseña en `/admin` (el dev-server lo imprime por consola).
4. Desactivar datos móviles y cambio automático de red; fijar el brillo bajo / pantalla apagable.
5. Comprobar desde un móvil cliente: abrir la web, ver canción, votar.
6. Tras reiniciar el teléfono: **abrir la app una vez** (Android 15 no permite arrancar el servicio multimedia desde el arranque del sistema) o configurar un launcher/modo kiosco.

## 3. Entorno de desarrollo

Requisitos en [architecture.md §1](architecture.md#1-requisitos-de-compilación). Hay que definir `JAVA_HOME` (JDK 17+) y
`ANDROID_HOME` (Android SDK), o crear `android/local.properties` con `sdk.dir=<ruta del SDK>`.

Sin emulador ni dispositivo, todo lo que no requiera Media3/SAF real se verifica con `:dev-server` + Playwright + pruebas JVM.

## 4. Comandos

```
cd android && gradlew :core:test :app:assembleDebug      # pruebas JVM + APK (copia web/dist a assets/web si existe)
cd android && gradlew :dev-server:run                    # servidor de escritorio en :8080 (JUKEBOX_PORT, JUKEBOX_WEB_DIST, JUKEBOX_DB)
cd web && npm install && npm run build                   # tsc + vite → web/dist  (construir ANTES del APK para incluir la web)
cd web && npx playwright install chromium && npx playwright test   # E2E: arranca el dev-server en :8081
cd web && npm run dev                                    # Vite con proxy /api → :8080 (JUKEBOX_URL para otro destino)
python tools/make_demo_music.py demo-music              # 49 MP3 de silencio con etiquetas ID3 reales (carpeta ignorada por git)
JUKEBOX_MUSIC_DIR=<ruta>/demo-music  JUKEBOX_AUTOSCAN=1  # variables de entorno: el dev-server indexa esa carpeta al arrancar
```

Nota: si `:dev-server:run` o un E2E falla por puerto ocupado, queda un `java` huérfano en :8080/:8081; ciérralo antes de reintentar.

## 5. Operación y recuperación

- Copia de seguridad de la BD: «Descargar copia» en Configuración de `/admin`; `allowBackup=false` implica que reinstalar borra los datos.
- Registro de errores recientes visible en el panel; sin credenciales ni cuerpos de login en logs.
- Tras un reinicio del proceso: la cola y la sesión se recuperan de SQLite (ver [voting-rules.md §5.6](voting-rules.md#56-reinicio)).
