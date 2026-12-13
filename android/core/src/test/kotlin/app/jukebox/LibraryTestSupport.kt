package app.jukebox

import app.jukebox.library.AudioMetadata
import app.jukebox.library.LibraryFile
import app.jukebox.library.LibrarySource
import app.jukebox.library.LibraryUnavailableException
import app.jukebox.library.ScanProgress
import java.io.IOException

/** Fuente en memoria con operaciones de “usuario”: mover, borrar, reescribir, desmontar. */
class FakeLibrarySource : LibrarySource {
    class Entry(var uri: String, var content: ByteArray, var mtime: Long, var meta: AudioMetadata, var cover: ByteArray? = null)

    override val label = "fake"
    val files = LinkedHashMap<String, Entry>()
    var unavailable = false
    var unreadable = emptySet<String>()
    var reads = 0

    // Un generador por semilla: semillas distintas → contenidos (y huellas) distintos; la misma semilla → contenido idéntico.
    fun content(seed: String, size: Int = 4_000) = ByteArray(size).also { java.util.Random(seed.hashCode().toLong()).nextBytes(it) }

    fun add(path: String, seed: String = path, meta: AudioMetadata, mtime: Long = 1_000L, size: Int = 4_000) {
        files[path] = Entry("fake:///$path", content(seed, size), mtime, meta)
    }

    fun move(from: String, to: String) {
        val e = files.remove(from)!!
        e.uri = "fake:///$to"
        files[to] = e
    }

    fun remove(path: String) { files.remove(path) }

    private fun byUri(uri: String) = files.values.first { it.uri == uri }

    override suspend fun list(): List<LibraryFile> {
        if (unavailable) throw LibraryUnavailableException("desmontado")
        return files.values.map { LibraryFile(it.uri, it.uri.substringAfterLast('/'), it.content.size.toLong(), it.mtime) }
    }

    override suspend fun readBytes(file: LibraryFile, offset: Long, length: Int): ByteArray {
        reads++
        if (file.uri in unreadable) throw IOException("ilegible")
        return byUri(file.uri).content.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    override suspend fun metadata(file: LibraryFile) = byUri(file.uri).meta
    override suspend fun embeddedCover(file: LibraryFile) = byUri(file.uri).cover

    override suspend fun delete(file: LibraryFile): Boolean = files.remove(file.uri.removePrefix("fake:///")) != null

    override suspend fun rename(file: LibraryFile, newName: String): LibraryFile {
        val from = file.uri.removePrefix("fake:///")
        val entry = files[from] ?: throw java.io.FileNotFoundException(from)
        val dir = from.substringBeforeLast('/', "")
        val to = if (dir.isEmpty()) newName else "$dir/$newName"
        if (to in files) throw java.io.IOException("ya existe $to")
        files.remove(from)
        entry.uri = "fake:///$to"
        files[to] = entry
        return LibraryFile(entry.uri, newName, entry.content.size.toLong(), entry.mtime)
    }
}

fun meta(title: String, artist: String = "Artista", album: String = "Álbum", year: Int? = 1985, genre: String? = "Rock", durationMs: Long = 200_000) =
    AudioMetadata(title = title, artist = artist, album = album, year = year, genre = genre, durationMs = durationMs)

suspend fun Jukebox.scanNow(source: LibrarySource, allowEmpty: Boolean = false): ScanProgress {
    check(indexer.tryAcquire())
    return indexer.scan(source, allowEmpty)
}
