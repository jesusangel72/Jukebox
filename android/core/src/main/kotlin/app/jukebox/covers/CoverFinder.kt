package app.jukebox.covers

import app.jukebox.library.Text
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Clave de portada: artista y álbum normalizados (todas las pistas del álbum la comparten). Sin álbum la portada es de la
 * pista: artista y título.
 */
object CoverKey {
    fun of(artist: String, album: String, title: String = "") =
        if (album.isEmpty()) "t:${Text.normalize(artist)}|${Text.normalize(title)}" else "${Text.normalize(artist)}|${Text.normalize(album)}"

    /** Anulación por pista (ficha de edición): una portada solo para esa canción, aunque tenga álbum. */
    fun forTrack(trackId: Long) = "track:$trackId"
}

/** Tipo de imagen por sus primeros bytes (nunca por lo que diga el cliente o el servidor remoto). */
object ImageSniffer {
    const val MAX_BYTES = 2 * 1024 * 1024

    fun mime(b: ByteArray): String? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
        b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        else -> null
    }
}

/**
 * Busca la portada fuera del teléfono por artista y título de la canción (la miniatura del resultado es la del álbum).
 * `null` = no existe; [IOException] = sin red o servicio caído (no se recuerda como «no existe»: se reintenta más tarde).
 */
fun interface CoverFinder {
    suspend fun find(artist: String, title: String): ByteArray?
}

/**
 * iTunes Search API (sin clave, sin cuenta). Se busca siempre por canción: se envía «artista título» con `entity=song` y se
 * descarga una miniatura de 400 px del resultado (la portada del álbum de esa canción).
 * Solo se sigue una URL de imagen `https` del dominio `mzstatic.com` y no se siguen redirecciones: el servidor remoto no
 * puede hacer que el teléfono pida otras direcciones de la red local.
 */
class ItunesCoverFinder(private val timeoutMs: Int = 8_000) : CoverFinder {
    override suspend fun find(artist: String, title: String): ByteArray? = withContext(Dispatchers.IO) {
        val term = URLEncoder.encode("$artist $title".trim(), "UTF-8")
        val body = get("https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=10", JSON_MAX) ?: return@withContext null
        val results = Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject["results"]?.jsonArray.orEmpty().map { it.jsonObject }
        val art = pick(results, artist, title) ?: return@withContext null
        val url = URL(art.replace("100x100bb", "400x400bb"))
        if (url.protocol != "https" || !(url.host == "mzstatic.com" || url.host.endsWith(".mzstatic.com"))) return@withContext null
        get(url.toString(), ImageSniffer.MAX_BYTES)?.takeIf { ImageSniffer.mime(it) != null }
    }

    private fun get(url: String, max: Int): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", "Jukebox/1.0")
            when (val code = c.responseCode) {
                200 -> Unit
                404 -> return null
                else -> throw IOException("HTTP $code de ${URL(url).host}") // 429, 5xx, redirecciones: no es «no existe»
            }
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) return null // demasiado grande: se descarta, no se guarda a medias
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val JSON_MAX = 512 * 1024
        private val decorations = Regex("\\s*[(\\[].*?[)\\]]")

        private fun base(s: String) = Text.normalize(s.replace(decorations, "")) // «Álbum (Deluxe Edition)» → «album»

        /**
         * URL de la miniatura del mejor resultado: misma canción (idéntico > igual sin edición > contiene) y el artista
         * coincide.
         */
        fun pick(results: List<JsonObject>, artist: String, title: String): String? {
            val wantTitle = base(title)
            val wantArtist = Text.normalize(artist)
            var best: String? = null
            var bestScore = 0
            for (r in results) {
                val rawName = r["trackName"]?.jsonPrimitive?.content ?: continue
                val name = base(rawName)
                val who = Text.normalize(r["artistName"]?.jsonPrimitive?.content ?: continue)
                val art = r["artworkUrl100"]?.jsonPrimitive?.content ?: continue
                val artistOk = wantArtist.isEmpty() || who.contains(wantArtist) || wantArtist.contains(who)
                val score = when {
                    !artistOk || wantTitle.isEmpty() -> 0
                    Text.normalize(rawName) == Text.normalize(title) -> 3 // idéntico, con su edición y todo
                    name == wantTitle -> 2
                    name.contains(wantTitle) || wantTitle.contains(name) -> 1
                    else -> 0
                }
                if (score > bestScore) { best = art; bestScore = score }
            }
            return best
        }
    }
}
