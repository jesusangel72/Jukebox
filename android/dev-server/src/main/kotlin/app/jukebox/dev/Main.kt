package app.jukebox.dev

import androidx.room.Room
import app.jukebox.Jukebox
import app.jukebox.covers.ItunesCoverFinder
import app.jukebox.library.AudioMetadata
import app.jukebox.library.DirectoryLibrarySource
import app.jukebox.library.MetadataReader
import app.jukebox.library.withFilenameFallback
import app.jukebox.metadata.MusicBrainzFinder
import app.jukebox.persistence.AppDatabase
import app.jukebox.playback.NoPlayerEngine
import app.jukebox.time.Clock
import app.jukebox.persistence.configure
import app.jukebox.server.AssetSource
import app.jukebox.server.ClientIpResolver
import app.jukebox.server.Ipv4
import app.jukebox.server.jukeboxModule
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey

/** Lee etiquetas ID3/Vorbis/MP4 con jaudiotagger; lo que falte se deduce del nombre del archivo. */
private val tagReader = MetadataReader { file ->
    val audio = AudioFileIO.read(file)
    val tag = audio.tag
    fun field(key: FieldKey) = tag?.getFirst(key)?.takeIf { it.isNotBlank() }
    AudioMetadata(
        title = field(FieldKey.TITLE),
        artist = field(FieldKey.ARTIST),
        album = field(FieldKey.ALBUM),
        durationMs = audio.audioHeader.trackLength * 1000L,
        trackNumber = field(FieldKey.TRACK)?.substringBefore('/')?.trim()?.toIntOrNull(),
        year = field(FieldKey.YEAR)?.take(4)?.toIntOrNull(),
        genre = field(FieldKey.GENRE),
    ).withFilenameFallback(file.name)
}

/** Servidor de escritorio: mismo `:core` que el APK, con la web servida desde `web/dist`. */
fun main() {
    Logger.getLogger("org.jaudiotagger").level = Level.OFF
    val port = System.getenv("JUKEBOX_PORT")?.toInt() ?: 8080
    val webDist = File(System.getenv("JUKEBOX_WEB_DIST") ?: "../../web/dist").canonicalFile
    val dbFile = File(System.getenv("JUKEBOX_DB") ?: "build/dev-server.db").absoluteFile.also { it.parentFile.mkdirs() }

    if (System.getenv("JUKEBOX_RESET_DB") == "1") listOf("", "-wal", "-shm").forEach { File(dbFile.path + it).delete() }
    val db = Room.databaseBuilder<AppDatabase>(dbFile.path).configure()
    val assets = AssetSource { path ->
        File(webDist, path).takeIf { it.isFile && it.canonicalPath.startsWith(webDist.path) }?.inputStream()
    }
    val simulate = System.getenv("JUKEBOX_SIMULATE_PLAYER") == "1"
    val simMs = System.getenv("JUKEBOX_SIM_TRACK_MS")?.toLong() ?: 30_000L
    val simulated = if (simulate) SimulatedPlayerEngine(Clock.System, simMs) else null
    // Las portadas se buscan en Internet solo si se pide (JUKEBOX_COVERS=1): las pruebas automáticas nunca salen de la máquina.
    val finder = if (System.getenv("JUKEBOX_COVERS") == "1") ItunesCoverFinder() else null
    val jukebox = Jukebox(db, player = simulated ?: NoPlayerEngine, coverFinder = finder, metadataFinder = MusicBrainzFinder())
    runBlocking { jukebox.start(System.getenv("JUKEBOX_DEV_SETUP_CODE")) }

    System.getenv("JUKEBOX_MUSIC_DIR")?.let { dir ->
        jukebox.librarySource = DirectoryLibrarySource(File(dir), tagReader) { f -> AudioFileIO.read(f).tag?.firstArtwork?.binaryData }
        println("Biblioteca: $dir (escanéala desde /admin → Biblioteca)")
        if (System.getenv("JUKEBOX_AUTOSCAN") == "1" && jukebox.indexer.tryAcquire()) {
            jukebox.scope.launch { jukebox.indexer.scan(jukebox.librarySource!!) }
        }
    }

    jukebox.covers.start(jukebox.scope)

    if (simulated != null) {
        simulated.start(jukebox.scope)
        jukebox.playback.start(jukebox.scope)
        println("Reproductor simulado (sin audio): cada canción dura ${simMs / 1000} s")
    }

    // Solo para desarrollo: permite simular varios clientes desde un mismo PC con la cabecera X-Dev-Client-Ip.
    // En el APK no existe: allí el cliente es siempre la IP de la conexión TCP.
    val resolver = if (System.getenv("JUKEBOX_DEV_IP_HEADER") == "1") {
        println("Atención: JUKEBOX_DEV_IP_HEADER=1 → la IP del cliente se toma de X-Dev-Client-Ip (solo desarrollo)")
        ClientIpResolver { call -> call.request.headers["X-Dev-Client-Ip"]?.takeIf { Ipv4.isAllowed(it) } ?: ClientIpResolver.Remote.resolve(call) }
    } else ClientIpResolver.Remote

    println("Jukebox dev-server en http://localhost:$port  (web: $webDist, db: $dbFile)")
    jukebox.adminAuth.setupCode.value?.let { println("Código de alta de administrador: $it  (úsalo en /admin)") }
    embeddedServer(CIO, host = "127.0.0.1", port = port) { jukeboxModule(jukebox, assets, resolver) }.start(wait = true)
}
