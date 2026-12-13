package app.jukebox

import app.jukebox.library.Text
import app.jukebox.library.TrackQuery
import app.jukebox.persistence.Track
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertTrue

class LibraryScaleTest {
    private val words = listOf("amor", "noche", "fuego", "baila", "luna", "corazon", "ciudad", "mar", "verano", "sol", "tiempo", "vida", "rock", "blues", "viento", "sueño")

    @Test
    fun `busqueda y filtros en una biblioteca de 50000 pistas tardan menos de 200 ms`() = runBlocking {
        val app = newJukebox().also { it.start() }
        val rnd = Random(42)
        val genres = (1..30).map { app.tags.create("Género $it", "GENRE", null, null, null).id }
        val decades = app.tags.list().filter { it.category == "DECADE" }.map { it.id }

        val load = measureTimeMillis {
            app.writer.write {
                repeat(50_000) { i ->
                    val title = (1..3).joinToString(" ") { words[rnd.nextInt(words.size)] } + " $i"
                    val artist = "Artista ${rnd.nextInt(2_000)}"
                    val album = "Álbum ${rnd.nextInt(5_000)}"
                    val id = app.db.tracks().insert(
                        Track(
                            source = "LOCAL", sourceTrackId = "fp$i", uri = "fake:///$i", title = title, artist = artist, album = album,
                            durationMs = 200_000, releaseYear = 1960 + rnd.nextInt(60),
                            searchText = Text.normalize("$title $artist $album"),
                        ),
                    )
                    app.db.tags().assign(id, genres[rnd.nextInt(genres.size)], 1, "INFERRED")
                    app.db.tags().assign(id, decades[rnd.nextInt(decades.size)], 1, "INFERRED")
                }
            }
        }

        val queries = mapOf(
            "texto (2 términos)" to TrackQuery(q = "amor noche"),
            "texto raro (sin resultados)" to TrackQuery(q = "zzzzqx"),
            "2 géneros + 1 década" to TrackQuery(tagIds = listOf(genres[0], genres[1], decades[2])),
            "texto + género + década" to TrackQuery(q = "luna", tagIds = listOf(genres[3], decades[1])),
            "listado completo, página 100" to TrackQuery(),
        )
        println("== Biblioteca 50 000 pistas (carga $load ms) ==")
        for ((name, q) in queries) {
            val page = if (name.startsWith("listado")) 100 else 0
            app.tracks.search(q, page, 50) // calentamiento
            val times = (1..7).map { measureTimeMillis { app.tracks.search(q, page, 50) } }.sorted()
            val median = times[times.size / 2]
            println("%-32s mediana %4d ms  (min %d, max %d)".format(name, median, times.first(), times.last()))
            assertTrue(median < 200, "$name tardó $median ms")
        }
    }
}
