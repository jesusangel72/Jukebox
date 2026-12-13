# Jukebox colaborativa

Convierte un teléfono Android en la jukebox de tu local o de tu fiesta. El teléfono reproduce tu propia música y los
asistentes votan desde su móvil qué canción suena después. Ellos no tienen que instalar nada: solo se conectan a la misma
Wi-Fi y abren una página web.

## Cómo funciona

1. Instala la app en un teléfono Android y conéctalo a los altavoces.
2. Elige la carpeta donde guardas tu música.
3. Conecta el teléfono a la Wi-Fi del local, o activa su punto de acceso.
4. La pantalla de la app muestra las direcciones de acceso y un código QR. Toca cualquier dirección para abrirla en el
   navegador. Los clientes solo tienen que escanear el QR.

La música sigue sonando con la pantalla apagada. Si el sistema cierra la app, al volver a abrirla recupera la cola y sigue
donde estaba. Tras reiniciar el teléfono hay que abrir la app a mano.

## Las tres páginas

| Dirección | Para quién | Qué hace |
|---|---|---|
| `/` | Clientes | Buscar canciones y votarlas |
| `/admin/` | Quien gestiona el local | Controlar la música, la cola y la configuración |
| `/proximas` | Una tele o monitor del local | Mostrar qué suena y qué viene después con portada de las canciones |

## Para los clientes (`/`)

- Muestra la canción que suena, con su portada, y las próximas de la cola.
- Busca por título o artista, y filtra por género, década u otras etiquetas.
- Vota canciones. Cuantos más votos, antes suenan.
- Tras votar hay que esperar un tiempo antes del siguiente voto. Un contador muestra cuánto falta.
- Funciona en cualquier móvil con navegador. Se adapta al tema claro u oscuro del teléfono.

## Para el administrador (`/admin/`)

**Panel y reproductor**
- Pausar, reanudar y saltar canciones.
- Ver el estado del servidor y cuántos clientes hay conectados.
- Aviso si muchos clientes comparten la misma IP, porque entonces comparten también el voto.

**Cola**
- Añadir canciones al final o con prioridad, o reproducir una al momento.
- Retirar canciones que añadió el administrador.
- Si nadie vota, la jukebox elige canciones sola para que nunca haya silencio (se puede desactivar).

**Discoteca**
- Escanear la carpeta de música y leer automáticamente título, artista, año y género de cada archivo.
- Corregir datos a mano o buscarlos en Internet (MusicBrainz) para completar género y década.
- Portadas: descarga automática desde Internet, o subirlas a mano.
- Bloquear canciones para que nadie pueda votarlas.
- Ver las canciones cuyo archivo ha desaparecido de la carpeta.

**Etiquetas**
- Organizar las canciones por género, década o etiquetas propias.
- Renombrar, archivar o fusionar etiquetas.

**Temáticas (fiestas)**
- Definir qué música se puede votar en cada fiesta. Por ejemplo, "Años 80", "Solo rock" o toda la discoteca.
- Combinar reglas por etiqueta y por año, y añadir o excluir canciones concretas a mano.
- Ver la lista de canciones resultante antes de activar la fiesta.
- Cambiar de fiesta sin cortar la canción que suena.
- Consultar el historial de fiestas anteriores.

**Configuración**
- Tiempo de espera entre votos de cada cliente.
- Cuánto tiempo debe pasar antes de que una canción o un artista se puedan repetir.
- Máximo de canciones votadas en la cola.
- Si se muestran los votos a los clientes, y qué filtros ven.
- Cambiar la contraseña de administrador.
- Descargar una copia de seguridad de la base de datos.
- Registro de todas las acciones de administración.

## Pantalla del local (`/proximas`)

Pensada para dejarla abierta en una tele o un monitor. Muestra en grande la canción que suena, las siguientes de la cola y el
código QR para que los clientes se unan.

## Acceso de administrador

La primera vez, la app muestra en el teléfono un **código de alta**. Introdúcelo en `/admin/` para crear tu contraseña.

Si olvidas la contraseña, pulsa **Restablecer contraseña de administrador** en el teléfono. La app genera un código nuevo.
Solo puede hacerlo alguien que tenga el teléfono en la mano.

## Requisitos y límites

- Un teléfono Android dedicado y tu propia colección de música en archivos. No usa servicios de streaming.
- El teléfono y los clientes deben estar en la misma red Wi-Fi.
- El voto se cuenta por dispositivo conectado (dirección IP), no por persona.
- La conexión no está cifrada (HTTP). Usa una Wi-Fi con contraseña.
- En el ajuste de batería, excluye la app del ahorro de energía para que no se detenga (hay un botón en la pantalla principal).
- Reproducir música en un local público requiere las licencias correspondientes (en España, SGAE y AGEDI/AIE). Esa
  obligación es del local, no de la app.

## Documentación técnica

- [Arquitectura y modelo de datos](docs/architecture.md)
- [Temáticas y reglas](docs/themes.md)
- [Votación y cola](docs/voting-rules.md)
- [API REST y WebSocket](docs/api.md)
- [Seguridad y licencias](docs/security.md)
- [Instalación y despliegue](docs/deployment.md)
