package app.jukebox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.room.Room
import app.jukebox.covers.ItunesCoverFinder
import app.jukebox.metadata.MusicBrainzFinder
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.configure
import app.jukebox.server.AssetSource
import app.jukebox.server.jukeboxModule
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.application.serverConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Anfitrión del servidor y del reproductor: servicio en primer plano (`mediaPlayback`) con ExoPlayer, bloqueo de CPU y de
 * Wi-Fi mientras viva, para que la música y el servidor sigan con la pantalla apagada. No hay MediaSession: los controles
 * del sistema (pantalla de bloqueo, Bluetooth) saltarían la cola; el administrador manda desde `/admin`.
 *
 * El servidor escucha en loopback + las IPv4 del Wi-Fi/hotspot. Cada [REBIND_CHECK_MS] se comprueban
 * las direcciones y, si la misma lectura distinta se confirma dos veces seguidas (otra red, hotspot
 * encendido/apagado), se reinicia el servidor (riesgo R10); una lectura transitoria no reenlaza.
 */
class JukeboxService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: EmbeddedServer<*, *>? = null
    private var db: AppDatabase? = null
    private var engine: ExoPlayerEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun notification(text: String) = Notification.Builder(this, CHANNEL)
        .setContentTitle("Jukebox en marcha")
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setOngoing(true)
        .addAction(
            Notification.Action.Builder(
                null, "Detener",
                PendingIntent.getService(this, 0, Intent(this, JukeboxService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
            ).build(),
        )
        .build()

    @Suppress("DEPRECATION") // FULL_HIGH_PERF es el único modo que mantiene el Wi-Fi activo con la pantalla apagada
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jukebox", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification("Esperando música"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)

        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jukebox:service")
            .apply { setReferenceCounted(false); acquire() }
        wifiLock = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "jukebox:wifi")
            .apply { setReferenceCounted(false); acquire() }

        val player = ExoPlayerEngine(this).also { engine = it }
        val database = Room.databaseBuilder<AppDatabase>(this, getDatabasePath("jukebox.db").absolutePath).configure()
        val jukebox = Jukebox(database, player = player, coverFinder = ItunesCoverFinder(), metadataFinder = MusicBrainzFinder())
        jukebox.librarySource = LibraryPrefs.source(this)
        db = database
        val assets = AssetSource { path -> runCatching { applicationContext.assets.open("web/$path") }.getOrNull() }

        scope.launch {
            jukebox.start()
            jukebox.playback.start(jukebox.scope)
            jukebox.covers.start(jukebox.scope)
            launch { jukebox.playback.label.collect { nm.notify(1, notification(it ?: "Esperando música")) } }
            JukeboxRuntime.jukebox = jukebox
            var bound: Set<String>? = null
            var candidate: Set<String>? = null
            while (isActive) {
                val addresses = LocalNetwork.ipv4(this@JukeboxService)
                if (addresses == bound) {
                    candidate = null
                } else if (bound == null || addresses == candidate) {
                    // En el primer arranque (bound == null) se enlaza de inmediato; después, solo cuando la misma
                    // lectura distinta se confirma dos veces seguidas (otra red, hotspot encendido/apagado). Una
                    // lectura transitoria (interfaces que aparecen/desaparecen un instante) no debe tirar el
                    // servidor ni vaciar la URL que ve el anfitrión.
                    server?.stop(200, 1000)
                    server = null
                    // Puertos en orden de preferencia: el 80 es el ideal para clientes (URL sin puerto), pero Android
                    // solo permite puertos < 1024 a apps con privilegios; si el núcleo lo rechaza se usa el 8080.
                    for (port in PORTS) {
                        server = runCatching {
                            embeddedServer(
                                CIO,
                                rootConfig = serverConfig { module { jukeboxModule(jukebox, assets) } },
                                configure = {
                                    connector { host = "127.0.0.1"; this.port = port }
                                    addresses.forEach { ip -> connector { host = ip; this.port = port } }
                                },
                            ).start(wait = false)
                        }.getOrNull()
                        if (server != null) {
                            JukeboxRuntime.port = port
                            break
                        }
                    }
                    bound = addresses
                    candidate = null
                    // Puerto 80 es el de HTTP por defecto: no hace falta escribirlo en la URL (y el QR es más simple).
                    val suffix = if (JukeboxRuntime.port == 80) "" else ":${JukeboxRuntime.port}"
                    JukeboxRuntime.urls.value = addresses.map { "http://$it$suffix" }
                } else {
                    candidate = addresses
                }
                delay(REBIND_CHECK_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Cerrar la app NO detiene el servicio (es lo que mantiene la música y el servidor); se para con «Detener» (notificación o pantalla).
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        JukeboxRuntime.jukebox?.scope?.cancel()
        server?.stop(500, 1500)
        runBlocking { engine?.release() }
        wifiLock?.release()
        wakeLock?.release()
        db?.close()
        JukeboxRuntime.jukebox = null
        super.onDestroy()
    }

    companion object {
        /** Puertos en orden de preferencia; se usa el primero que el sistema permita enlazar. */
        val PORTS = listOf(80, 8080)
        private const val ACTION_STOP = "app.jukebox.STOP"
        private const val CHANNEL = "jukebox"
        private const val REBIND_CHECK_MS = 15_000L
    }
}
