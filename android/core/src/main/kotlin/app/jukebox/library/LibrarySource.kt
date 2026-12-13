package app.jukebox.library

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Un archivo de audio encontrado en la fuente. `uri` es la referencia de reproducción y puede cambiar si se mueve. */
data class LibraryFile(val uri: String, val name: String, val sizeBytes: Long, val modifiedMs: Long)

data class AudioMetadata(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long = 0,
    val trackNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
)

/** La raíz de la biblioteca no es accesible (tarjeta SD retirada, permiso revocado…). El escaneo se aborta sin tocar nada. */
class LibraryUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Origen de los archivos de música. Implementaciones: carpeta del sistema de archivos (dev-server, tests),
 * SAF en Android, y una falsa en memoria para pruebas.
 */
interface LibrarySource {
    val label: String

    /** Recorre toda la fuente. Lanza [LibraryUnavailableException] si la raíz no es accesible. */
    // ponytail: devuelve la lista completa en memoria (~100 B por archivo → 5 MB con 50 000 pistas).
    suspend fun list(): List<LibraryFile>

    suspend fun readBytes(file: LibraryFile, offset: Long, length: Int): ByteArray

    /** Borra [file] del almacenamiento (gestión de la discoteca). `true` = existía y se borró; `false` = ya no estaba. IOException = no se pudo. */
    suspend fun delete(file: LibraryFile): Boolean

    /**
     * Renombra [file] a [newName] dentro de su misma carpeta (edición del título desde la administración).
     * Devuelve el [LibraryFile] ya renombrado (uri nueva). IOException si no se pudo (p. ej. nombre ya ocupado): nunca sobrescribe.
     */
    suspend fun rename(file: LibraryFile, newName: String): LibraryFile

    suspend fun metadata(file: LibraryFile): AudioMetadata

    /** Portada incrustada en el archivo (JPEG/PNG/WebP), si la tiene. Por defecto ninguna. */
    suspend fun embeddedCover(file: LibraryFile): ByteArray? = null
}

fun interface MetadataReader {
    fun read(file: File): AudioMetadata
}

/** Huella estable del contenido: SHA-256 de (tamaño ‖ 64 KiB centrales). No depende del nombre ni de la ubicación. */
object Fingerprint {
    private const val SAMPLE = 64 * 1024

    suspend fun of(source: LibrarySource, file: LibraryFile): String {
        if (file.sizeBytes <= 0) throw IOException("Archivo vacío")
        val length = minOf(SAMPLE.toLong(), file.sizeBytes).toInt()
        val bytes = source.readBytes(file, (file.sizeBytes - length) / 2, length)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ByteBuffer.allocate(8).putLong(file.sizeBytes).array())
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

object Text {
    private val marks = Regex("\\p{Mn}+")
    private val spaces = Regex("\\s+")

    /** Minúsculas, sin acentos, espacios colapsados. Base de búsquedas y de unicidad de etiquetas. */
    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase().replace(spaces, " ").trim()

    /** Escapa los comodines de LIKE (con `\` como carácter de escape). */
    fun likeEscape(s: String): String = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private val apostrophes = Regex("['’]")

    /**
     * Hasta 4 términos normalizados y escapados; los que faltan son '' (siempre coinciden).
     * Los apóstrofos se quitan («dont» encuentra «Don't», igual que hace `SEARCH_TEXT` en el DAO).
     */
    fun searchTerms(q: String): List<String> {
        val terms = normalize(q).replace(apostrophes, "").split(' ').filter { it.isNotEmpty() }.take(4).map(::likeEscape)
        return terms + List(4 - terms.size) { "" }
    }
}

/** Metadatos deducidos del nombre del archivo: `01 - Artista - Título (1985)`. Último recurso si el archivo no tiene etiquetas. */
object FilenameMetadata {
    private val year = Regex("\\((\\d{4})\\)\\s*$")

    fun parse(fileName: String): AudioMetadata {
        var base = fileName.substringBeforeLast('.', fileName).trim()
        val y = year.find(base)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1900..2100 }
        if (y != null) base = base.replace(year, "").trim()
        val parts = base.split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
        var track: Int? = null
        var rest = parts
        if (parts.size >= 3 && parts[0].all(Char::isDigit)) {
            track = parts[0].toIntOrNull()
            rest = parts.drop(1)
        }
        return when (rest.size) {
            0 -> AudioMetadata(title = base, year = y)
            1 -> AudioMetadata(title = rest[0], year = y, trackNumber = track)
            else -> AudioMetadata(artist = rest[0], title = rest.drop(1).joinToString(" - "), year = y, trackNumber = track)
        }
    }
}

/** Completa con lo deducible del nombre del archivo lo que las etiquetas del propio archivo no traen. */
fun AudioMetadata.withFilenameFallback(fileName: String): AudioMetadata {
    val f = FilenameMetadata.parse(fileName)
    return copy(
        title = title?.takeIf { it.isNotBlank() } ?: f.title,
        artist = artist?.takeIf { it.isNotBlank() } ?: f.artist,
        year = year ?: f.year,
        trackNumber = trackNumber ?: f.trackNumber,
    )
}

/** Carpeta del sistema de archivos. Sirve al dev-server y a las pruebas; en Android se usa SAF. */
class DirectoryLibrarySource(
    private val root: File,
    private val reader: MetadataReader = MetadataReader { FilenameMetadata.parse(it.name) },
    private val coverReader: (File) -> ByteArray? = { null },
) : LibrarySource {
    override val label: String get() = root.path

    override suspend fun list(): List<LibraryFile> = withContext(Dispatchers.IO) {
        if (!root.isDirectory) throw LibraryUnavailableException("No se puede acceder a ${root.path}")
        root.walkTopDown()
            .onFail { f, e -> throw LibraryUnavailableException("No se puede leer ${f.path}", e) }
            .filter { it.isFile && it.extension.lowercase() in EXTENSIONS }
            .map { LibraryFile(it.toURI().toString(), it.name, it.length(), it.lastModified()) }
            .toList()
    }

    override suspend fun readBytes(file: LibraryFile, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        RandomAccessFile(File(java.net.URI(file.uri)), "r").use { raf ->
            raf.seek(offset)
            ByteArray(length).also { raf.readFully(it) }
        }
    }

    override suspend fun metadata(file: LibraryFile): AudioMetadata = withContext(Dispatchers.IO) {
        runCatching { reader.read(File(java.net.URI(file.uri))) }.getOrDefault(AudioMetadata())
    }

    override suspend fun delete(file: LibraryFile): Boolean = withContext(Dispatchers.IO) {
        File(java.net.URI(file.uri)).delete()
    }

    // Sin REPLACE_EXISTING: si el nombre ya está ocupado, Files.move falla y no se pierde ningún archivo.
    override suspend fun rename(file: LibraryFile, newName: String): LibraryFile = withContext(Dispatchers.IO) {
        val from = File(java.net.URI(file.uri))
        val to = File(from.parentFile, newName)
        java.nio.file.Files.move(from.toPath(), to.toPath())
        LibraryFile(to.toURI().toString(), to.name, to.length(), to.lastModified())
    }

    override suspend fun embeddedCover(file: LibraryFile): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { coverReader(File(java.net.URI(file.uri))) }.getOrNull()
    }

    companion object {
        val EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav")
    }
}
