package app.jukebox.metadata

import app.jukebox.library.Text
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Datos públicos de una canción: año de primera publicación y géneros (los más votados). */
data class RecordingMetadata(val artist: String, val title: String, val year: Int?, val genres: List<String>)

/** `null` = no encontrada; [IOException] = sin red o servicio caído (no se confunde con «no existe»). */
fun interface MetadataFinder {
    /** [album] afina la búsqueda: la misma canción aparece en decenas de ediciones y recopilatorios. */
    suspend fun find(artist: String, title: String, album: String): RecordingMetadata?
}

/**
 * MusicBrainz (sin clave ni cuenta; solo se usa a petición del administrador).
 * Se busca la grabación por artista, título y (si se conoce) álbum, se elige el mejor resultado y se devuelve el año
 * del grupo de ediciones que lleva el título de la canción (el sencillo o el álbum original) con los géneros de ese
 * grupo: en MusicBrainz los géneros cuelgan del grupo de ediciones, no de la grabación.
 * Una misma canción aparece como decenas de grabaciones distintas, muchas con fecha de reedición o recopilatorio; el
 * grupo de ediciones con su título es lo único que apunta a la publicación original.
 * Solo se pide a `musicbrainz.org`, no se siguen redirecciones y se reintenta una vez si el servicio limita el ritmo.
 */
class MusicBrainzFinder(
    private val timeoutMs: Int = 8_000,
    private val retryDelayMs: Long = 1_200,
    private val requestGapMs: Long = 1_000,
) : MetadataFinder {
    // Una consulta por segundo de verdad: cada pista hace 4-5 peticiones (grabación, antiguas, grupo, géneros), no
    // basta con esperar entre pistas. El mutex además las hace secuenciales.
    private val gate = Mutex()
    private var lastRequestAt = 0L
    override suspend fun find(artist: String, title: String, album: String): RecordingMetadata? = withContext(Dispatchers.IO) {
        val base = """artist:"${escape(artist)}" AND recording:"${escape(title)}""""
        val byAlbum = if (album.isEmpty()) null else search("$base AND release:\"${escape(album)}\"$OFFICIAL_ONLY")
        // Con álbum se busca primero la edición concreta; si no aparece (nombre distinto en el archivo), sin él.
        val recordings = buildList {
            addAll(byAlbum?.takeIf { it.isNotEmpty() } ?: search(base + OFFICIAL_ONLY)?.takeIf { it.isNotEmpty() } ?: search(base).orEmpty())
            // Las 25 primeras por relevancia a veces no traen la grabación original (una copia de recopilatorio la
            // tapa y su fecha de reedición manda). Acotada a publicaciones antiguas, la original siempre aparece.
            addAll(search(base + OFFICIAL_ONLY + OLD_WINDOW).orEmpty())
        }.distinctBy { it["id"]?.jsonPrimitive?.content }
        val best = pick(recordings, artist, title) ?: return@withContext null
        // El año sale del grupo de ediciones con el título de la canción (el sencillo o el álbum original). Si no hay
        // ninguno con ese título (canción que nunca fue sencillo y álbum con otro nombre), del álbum de la grabación.
        val group = groupWithTitle(artist, title) ?: releaseGroupId(best)?.let { lookupReleaseGroup(it) }
        val m = metadata(best, group?.genres.orEmpty()) ?: return@withContext null
        // El más antiguo de los dos: ni una recopilación llamada como la canción puede hacer más nuevo el año de la
        // grabación, ni un duplicado de grabación con fecha de reedición puede tapar el grupo original.
        m.copy(year = listOfNotNull(m.year, group?.year).minOrNull())
    }

    private suspend fun search(query: String): List<JsonObject>? =
        get("https://musicbrainz.org/ws/2/recording?query=${URLEncoder.encode(query, "UTF-8")}&fmt=json&limit=25")?.let { parseSearch(it) }

    /** Grupo de ediciones (sencillo, EP o álbum) que lleva el título de la canción, con su primera edición más antigua. */
    private suspend fun groupWithTitle(artist: String, title: String): ReleaseGroup? {
        // Aquí «NOT secondarytype:compilation» sí es seguro (es propiedad del propio grupo, no de sus ediciones) y
        // quita recopilaciones cuyo título se parece al de la canción.
        val query = """artist:"${escape(artist)}" AND releasegroup:(${groupPhrases(title)}) AND NOT secondarytype:compilation"""
        val body = get("https://musicbrainz.org/ws/2/release-group?query=${URLEncoder.encode(query, "UTF-8")}&fmt=json&limit=25")
            ?: return null
        val group = pickGroup(parseGroups(body), title) ?: return null
        val id = group["id"]?.jsonPrimitive?.content ?: return null
        // El año ya viene en la búsqueda: si la petición de géneros falla (MusicBrainz limita el ritmo), no se pierde.
        return lookupReleaseGroup(id) ?: ReleaseGroup(emptyList(), yearOf(group))
    }

    /**
     * Géneros (los más votados primero) y año de primera edición del grupo de ediciones. Un fallo aquí no invalida el
     * resto de metadatos.
     */
    private suspend fun lookupReleaseGroup(id: String): ReleaseGroup? = try {
        val body = get("https://musicbrainz.org/ws/2/release-group/$id?inc=genres&fmt=json") ?: return null
        val o = json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
        ReleaseGroup(names(o["genres"]?.jsonArray), o["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull())
    } catch (e: IOException) {
        null
    }

    private class ReleaseGroup(val genres: List<String>, val year: Int?)

    private suspend fun get(url: String): ByteArray? = gate.withLock {
        val wait = lastRequestAt + requestGapMs - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        lastRequestAt = System.currentTimeMillis()
        repeat(MAX_ATTEMPTS) { attempt ->
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = timeoutMs
                c.readTimeout = timeoutMs
                // Solo ASCII: musicbrainz.org responde 503 a una cabecera con acentos.
                c.setRequestProperty("User-Agent", "Jukebox/1.0 (local music player)")
                c.setRequestProperty("Accept", "application/json")
                when (val code = c.responseCode) {
                    200 -> Unit
                    404 -> return null
                    429, 503 -> {
                        // Límite de ritmo de MusicBrainz (1 consulta/s): se reintenta con espera creciente.
                        if (attempt == MAX_ATTEMPTS - 1) throw IOException("HTTP $code de musicbrainz.org")
                        delay(retryDelayMs * (attempt + 1))
                        return@repeat
                    }
                    else -> throw IOException("HTTP $code de musicbrainz.org") // redirecciones, 5xx: no es «no existe»
                }
                val out = java.io.ByteArrayOutputStream()
                c.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > JSON_MAX) return null // demasiado grande: se descarta
                    }
                }
                return out.toByteArray()
            } finally {
                c.disconnect()
            }
        }
        return null
    }

    companion object {
        // La consulta acotada por fecha devuelve grabaciones con decenas de ediciones cada una y pasa de 1 MB.
        private const val JSON_MAX = 8 * 1024 * 1024
        private const val OLD_WINDOW = " AND firstreleasedate:[1900 TO 1999]"
        private const val MAX_ATTEMPTS = 3
        private const val MAX_GENRES = 3
        // Filtrar con «NOT secondarytype:…» en la consulta expulsaría la grabación original: el índice la descarta en
        // cuanto aparece en algún recopilatorio. Se descarta en [pick], que ve las ediciones de cada resultado.
        private const val OFFICIAL_ONLY = " AND status:official"
        private val decorations = Regex("\\s*[(\\[].*?[)\\]]")
        private val json = Json { ignoreUnknownKeys = true }

        private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

        /**
         * El título del archivo suele añadir palabras que MusicBrainz no usa («I Say a Little Prayer **For You**»): se
         * buscan también sus prefijos para que el grupo original aparezca en los resultados.
         */
        fun groupPhrases(title: String): String {
            val words = base(title).split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) return "\"\""
            return (words.size downTo 2).joinToString(" OR ") { "\"${escape(words.take(it).joinToString(" "))}\"" }
                .ifEmpty { "\"${escape(words[0])}\"" }
        }

        private fun base(s: String) = Text.normalize(s.replace(decorations, "")) // «Canción (Remaster)» → «cancion»

        fun parseSearch(body: ByteArray): List<JsonObject> =
            json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject["recordings"]?.jsonArray.orEmpty().map { it.jsonObject }

        fun parseGroups(body: ByteArray): List<JsonObject> =
            json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject["release-groups"]?.jsonArray.orEmpty().map { it.jsonObject }

        /**
         * Grupo de ediciones con ese título y primera edición más antigua. Si ninguno lo lleva tal cual, vale el que
         * alarga el título del archivo («… For You»); los sencillos de MusicBrainz suelen titularse «Cara A / Cara B».
         * El título del grupo NO se limpia de paréntesis: «Respect (And Other Hits)» es una recopilación, no la
         * canción «Respect».
         */
        fun pickGroup(groups: List<JsonObject>, title: String): JsonObject? {
            val want = base(title)
            if (want.isEmpty()) return null
            val found = groups.mapNotNull { g ->
                val year = yearOf(g) ?: return@mapNotNull null
                val tier = groupTier(Text.normalize(g["title"]?.jsonPrimitive?.content.orEmpty()), want)
                if (tier == 0) null else Triple(g, tier, year)
            }
            // La primera edición manda; a igual año, el título exacto (una recopilación llamada como la canción no
            // puede imponer su año).
            return found.minWithOrNull(compareBy({ it.third }, { -it.second }))?.first
        }

        private fun yearOf(o: JsonObject): Int? =
            o["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull()

        /** 2 = mismo título; 1 = el archivo le añade palabras; 0 = no es la misma canción. */
        private fun groupTier(name: String, want: String): Int {
            val parts = name.split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.any { it == want }) return 2
            // Solo se perdona que el archivo alargue el título («… For You»). Al revés no: «Canción - Bamboo» es una
            // versión distinta, no la misma canción con colectilla.
            return if (parts.any { p -> p.contains(' ') && want.startsWith("$p ") }) 1 else 0
        }

        /**
         * Mejor resultado, por orden: título exacto, editado por el propio artista (no una copia suelta de
         * recopilatorio de «Various Artists») y año más antiguo.
         */
        fun pick(recordings: List<JsonObject>, artist: String, title: String): JsonObject? {
            val wantTitle = base(title)
            val wantArtist = Text.normalize(artist)
            var best: JsonObject? = null
            var bestYear = Int.MAX_VALUE
            var bestScore = 0
            var bestOwn = false
            for (r in recordings) {
                val rawTitle = r["title"]?.jsonPrimitive?.content ?: continue
                val artistOk = wantArtist.isEmpty() || sameArtist(artistCredit(r), wantArtist)
                val score = when {
                    !artistOk || wantTitle.isEmpty() -> 0
                    Text.normalize(rawTitle) == Text.normalize(title) -> 3
                    base(rawTitle) == wantTitle -> 2
                    base(rawTitle).contains(wantTitle) || wantTitle.contains(base(rawTitle)) -> 1
                    else -> 0
                }
                if (score == 0) continue
                // «Canción (Remix)» o «Canción (Live)» puntúan menos aunque su año sea anterior: se busca la original.
                val own = ownRelease(r)
                val year = metadata(r)?.year ?: Int.MAX_VALUE
                val better = score > bestScore ||
                    (score == bestScore && own != bestOwn && own) ||
                    (score == bestScore && own == bestOwn && year < bestYear)
                if (better) { best = r; bestYear = year; bestScore = score; bestOwn = own }
            }
            return best
        }

        /** ¿Alguna de sus ediciones es del propio artista? Las copias de recopilatorio son de «Various Artists». */
        private fun ownRelease(r: JsonObject): Boolean {
            val who = words(artistCredit(r))
            return who.isNotEmpty() && r["releases"]?.jsonArray.orEmpty().any { words(artistCredit(it.jsonObject)).containsAll(who) }
        }

        /** «Queen» casa con «Queen & David Bowie», no con «Queens of the Stone Age». */
        private fun sameArtist(credit: String, want: String): Boolean {
            val who = words(credit)
            val need = words(want)
            return who.isNotEmpty() && (who.containsAll(need) || need.containsAll(who))
        }

        private val separators = Regex("[^\\p{L}\\p{N}]+")

        private fun words(s: String) = Text.normalize(s).split(separators).filter { it.isNotEmpty() }.toSet()

        /** [albumGenres] = géneros del grupo de ediciones (álbum), los más votados primero. */
        fun metadata(r: JsonObject, albumGenres: List<String> = emptyList()): RecordingMetadata? {
            val title = r["title"]?.jsonPrimitive?.content ?: return null
            // Año más antiguo conocido: la grabación compartida conserva el de su primera edición aunque la pista venga de un recopilatorio.
            val year = (listOfNotNull(r["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull()) +
                r["releases"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull() }).minOrNull()
            val genres = (albumGenres + names(r["genres"]?.jsonArray ?: r["tags"]?.jsonArray))
                .distinctBy { Text.normalize(it) }
                .take(MAX_GENRES)
            return RecordingMetadata(artistCredit(r), title, year, genres)
        }

        /** Grupo de ediciones (álbum) de la edición más antigua: el original, no una reedición posterior. */
        fun releaseGroupId(r: JsonObject): String? =
            r["releases"]?.jsonArray.orEmpty()
                .sortedBy { it.jsonObject["date"]?.jsonPrimitive?.content ?: "9999" } // ISO: el orden textual ya es cronológico
                .mapNotNull { it.jsonObject["release-group"]?.jsonObject?.get("id")?.jsonPrimitive?.content }
                .firstOrNull()

        private fun artistCredit(r: JsonObject): String =
            r["artist-credit"]?.jsonArray.orEmpty().joinToString("") { c ->
                (c.jsonObject["name"]?.jsonPrimitive?.content ?: c.jsonObject["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()) +
                    (c.jsonObject["joinphrase"]?.jsonPrimitive?.content.orEmpty())
            }.trim()

        /** Nombres de géneros o etiquetas, los más votados primero, sin repetir. */
        private fun names(array: JsonArray?): List<String> =
            array.orEmpty()
                .mapNotNull { g -> g.jsonObject["name"]?.jsonPrimitive?.content?.trim()?.let { it to (g.jsonObject["count"]?.jsonPrimitive?.intOrNull ?: 0) } }
                .filter { it.first.isNotEmpty() }
                .sortedByDescending { it.second }
                .map { it.first }
    }
}
