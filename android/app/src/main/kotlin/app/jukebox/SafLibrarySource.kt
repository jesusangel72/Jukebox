package app.jukebox

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import app.jukebox.library.AudioMetadata
import app.jukebox.library.DirectoryLibrarySource
import app.jukebox.library.LibraryFile
import app.jukebox.library.LibrarySource
import app.jukebox.library.LibraryUnavailableException
import app.jukebox.library.withFilenameFallback
import java.io.FileInputStream
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Biblioteca en una carpeta elegida con el selector del sistema (SAF, permiso persistente).
 * Sin pruebas automáticas: requiere dispositivo (ver docs/deployment.md, matriz de verificación).
 */
class SafLibrarySource(private val context: Context, private val tree: Uri) : LibrarySource {
    override val label: String get() = Uri.decode(tree.lastPathSegment ?: tree.toString())

    override suspend fun list(): List<LibraryFile> = withContext(Dispatchers.IO) {
        val out = ArrayList<LibraryFile>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val pending = ArrayDeque(listOf(rootId))
        var first = true
        while (pending.isNotEmpty()) {
            val dirId = pending.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
            val cursor = try {
                context.contentResolver.query(children, COLUMNS, null, null, null)
            } catch (e: Exception) { // SecurityException si se revocó el permiso, IllegalArgument si la carpeta ya no existe
                if (first) throw LibraryUnavailableException("No se puede acceder a la carpeta de música", e)
                throw LibraryUnavailableException("Error leyendo una subcarpeta", e)
            } ?: throw LibraryUnavailableException("La carpeta de música no está disponible")
            first = false
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        pending.addLast(id)
                    } else if (mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in DirectoryLibrarySource.EXTENSIONS) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        out += LibraryFile(uri.toString(), name, c.getLong(3), c.getLong(4))
                    }
                }
            }
        }
        out
    }

    override suspend fun readBytes(file: LibraryFile, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        val pfd = context.contentResolver.openFileDescriptor(Uri.parse(file.uri), "r") ?: throw java.io.IOException("No se puede abrir ${file.name}")
        pfd.use {
            FileInputStream(it.fileDescriptor).channel.use { ch ->
                ch.position(offset)
                val buf = java.nio.ByteBuffer.allocate(length)
                while (buf.hasRemaining() && ch.read(buf) >= 0) Unit
                if (buf.hasRemaining()) throw java.io.IOException("Lectura incompleta de ${file.name}")
                buf.array()
            }
        }
    }

    override suspend fun metadata(file: LibraryFile): AudioMetadata = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, Uri.parse(file.uri))
            fun s(key: Int) = r.extractMetadata(key)?.takeIf { it.isNotBlank() }
            AudioMetadata(
                title = s(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = s(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: s(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = s(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = s(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                trackNumber = s(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)?.substringBefore('/')?.toIntOrNull(),
                year = s(MediaMetadataRetriever.METADATA_KEY_YEAR)?.take(4)?.toIntOrNull(),
                genre = s(MediaMetadataRetriever.METADATA_KEY_GENRE),
            ).withFilenameFallback(file.name)
        } catch (e: Exception) {
            AudioMetadata().withFilenameFallback(file.name)
        } finally {
            r.release()
        }
    }

    override suspend fun embeddedCover(file: LibraryFile): ByteArray? = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, Uri.parse(file.uri))
            r.embeddedPicture
        } catch (e: Exception) {
            null
        } finally {
            r.release()
        }
    }

    override suspend fun delete(file: LibraryFile): Boolean = withContext(Dispatchers.IO) {
        try {
            DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(file.uri))
        } catch (e: FileNotFoundException) {
            false // ya no estaba
        } catch (e: Exception) { // SecurityException (permiso revocado) o proveedor de solo lectura
            throw LibraryUnavailableException("No se puede borrar ${file.name}", e)
        }
    }

    override suspend fun rename(file: LibraryFile, newName: String): LibraryFile = withContext(Dispatchers.IO) {
        try {
            // Devuelve el documento renombrado (uri nueva); falla si el nombre ya existe: no sobrescribe.
            val renamed = DocumentsContract.renameDocument(context.contentResolver, Uri.parse(file.uri), newName)
                ?: throw java.io.IOException("El proveedor no devolvió resultado")
            LibraryFile(renamed.toString(), newName, file.sizeBytes, file.modifiedMs)
        } catch (e: Exception) { // FileNotFoundException (ya no estaba), SecurityException (permiso revocado), proveedor de solo lectura…
            throw LibraryUnavailableException("No se puede renombrar ${file.name}", e)
        }
    }

    private companion object {
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}
