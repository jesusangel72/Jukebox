package app.jukebox

import app.jukebox.library.AudioMetadata
import app.jukebox.library.TrackQuery
import app.jukebox.metadata.MetadataFinder
import app.jukebox.metadata.MusicBrainzFinder
import app.jukebox.metadata.RecordingMetadata
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class MetadataTest {
    private val searchBody = """
        {"recordings":[
          {"id":"1","score":100,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Queen","joinphrase":""}],
           "first-release-date":"1975-10-31","genres":[{"name":"rock","count":2},{"name":"progressive rock","count":1}],
           "tags":[{"name":"british","count":9}]},
          {"id":"2","score":95,"title":"Bohemian Rhapsody (Remastered)","artist-credit":[{"name":"Queen","joinphrase":""}],
           "first-release-date":"2011-01-01","genres":[{"name":"hard rock","count":1}]},
          {"id":"3","score":90,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Some Cover Band","joinphrase":""}],
           "releases":[{"date":"2001-05-01"},{"date":"1999-01-01"}],"genres":[{"name":"pop","count":1}]}
        ]}
    """.trimIndent()

    @Test
    fun `elige la grabacion del mismo artista y titulo y toma año y generos votados`() {
        val recordings = MusicBrainzFinder.parseSearch(searchBody.toByteArray())
        val best = MusicBrainzFinder.pick(recordings, "Queen", "Bohemian Rhapsody")!!
        val m = MusicBrainzFinder.metadata(best)!!
        assertEquals("Queen", m.artist)
        assertEquals(1975, m.year)
        assertEquals(listOf("rock", "progressive rock"), m.genres, "los más votados primero; los tags folclóricos no sustituyen a los géneros")
        assertNull(MusicBrainzFinder.pick(recordings, "Blind Guardian", "Bohemian Rhapsody"))
    }

    @Test
    fun `sin fecha de primera publicacion usa la mas antigua de sus ediciones`() {
        val recordings = MusicBrainzFinder.parseSearch(searchBody.toByteArray())
        val m = MusicBrainzFinder.metadata(recordings.first { it["id"]!!.jsonPrimitive.content == "3" })!!
        assertEquals(1999, m.year)
        assertEquals(listOf("pop"), m.genres)
    }

    @Test
    fun `los generos del album mandan y los saca del grupo de ediciones`() {
        val recordings = MusicBrainzFinder.parseSearch(searchBody.toByteArray())
        val best = MusicBrainzFinder.pick(recordings, "Queen", "Bohemian Rhapsody")!!
        val releases = """
            {"title":"Bohemian Rhapsody","first-release-date":"1975-10-31",
             "releases":[{"date":"2005-03-01","release-group":{"id":"rg-reedicion","primary-type":"Album"}},
                         {"date":"1975-10-31","release-group":{"id":"rg-1","primary-type":"Album"}}]}
        """.trimIndent()
        val withReleases = Json.parseToJsonElement(releases).jsonObject
        assertEquals("rg-1", MusicBrainzFinder.releaseGroupId(withReleases), "el grupo de la edición más antigua")
        val m = MusicBrainzFinder.metadata(withReleases, listOf("hard rock", "glam rock"))!!
        assertEquals(1975, m.year, "el año más antiguo conocido")
        assertEquals(listOf("hard rock", "glam rock"), m.genres)
        assertNull(MusicBrainzFinder.releaseGroupId(best), "un resultado sin ediciones no tiene grupo")
    }

    @Test
    fun `buscar metadatos añade decada y generos como INFERRED sin tocar las etiquetas existentes`() = testServer(
        app = newJukebox(metadataFinder = MetadataFinder { _, _, _ -> RecordingMetadata("Queen", "Bohemian Rhapsody", 1999, listOf("Pop", "Rock")) }),
    ) { app ->
        val src = FakeLibrarySource()
        src.add("queen.mp3", meta = AudioMetadata(title = "Bohemian Rhapsody", artist = "Queen", album = "A Night at the Opera", year = 1986))
        app.librarySource = src
        app.scanNow(src)
        val trackId = app.tracks.search(TrackQuery(), 0, 10).items.single().id
        val cookie = client.adminCookie(app)

        val res = client.post("/api/v1/admin/tracks/$trackId/metadata") { cookie(cookie); json("{}") }
        assertEquals(HttpStatusCode.OK, res.status)
        val body = res.bodyJson()
        assertTrue(body["found"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1999, body["year"]!!.jsonPrimitive.int)
        assertEquals(setOf("Pop", "Rock"), body["tagsAdded"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(), "la década del archivo ya existe: no se añade otra")
        assertEquals(setOf("1980s", "Pop", "Rock"), body["track"]!!.jsonObject["tags"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())

        val track = client.get("/api/v1/admin/tracks/$trackId") { cookie(cookie) }.bodyJson()
        val tags = track["tags"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("1980s", "Pop", "Rock"), tags.map { it["name"]!!.jsonPrimitive.content }.toSet())
        assertEquals("IMPORT", tags.single { it["name"]!!.jsonPrimitive.content == "1980s" }["source"]!!.jsonPrimitive.content)
        assertTrue(tags.filter { it["name"]!!.jsonPrimitive.content != "1980s" }.all { it["source"]!!.jsonPrimitive.content == "INFERRED" })
    }

    @Test
    fun `repetir la busqueda sustituye la decada y el genero de la anterior`() = testServer(
        app = newJukebox(metadataFinder = MetadataFinder { _, _, _ -> RecordingMetadata("Aretha Franklin", "I Say a Little Prayer", 1968, listOf("Soul")) }),
    ) { app ->
        val src = FakeLibrarySource()
        src.add("aretha.mp3", meta = AudioMetadata(title = "I Say A Little Prayer For You", artist = "Aretha Franklin"))
        app.librarySource = src
        app.scanNow(src)
        val trackId = app.tracks.search(TrackQuery(), 0, 10).items.single().id
        // Lo que dejó una búsqueda antigua equivocada.
        listOf("2000s" to "DECADE", "Electronic" to "GENRE").forEach { (name, category) ->
            app.db.tags().assign(trackId, app.tags.getOrCreate(category, name).id, 1, "INFERRED")
        }
        val cookie = client.adminCookie(app)

        val body = client.post("/api/v1/admin/tracks/$trackId/metadata") { cookie(cookie); json("{}") }.bodyJson()
        assertEquals(1968, body["year"]!!.jsonPrimitive.int)
        assertEquals(setOf("1960s", "Soul"), body["track"]!!.jsonObject["tags"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())
    }

    @Test
    fun `sin buscador de metadatos la operacion no esta disponible`() = testServer { app ->
        val src = FakeLibrarySource()
        src.add("queen.mp3", meta = AudioMetadata(title = "Bohemian Rhapsody", artist = "Queen"))
        app.librarySource = src
        app.scanNow(src)
        val trackId = app.tracks.search(TrackQuery(), 0, 10).items.single().id
        val cookie = client.adminCookie(app)
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/admin/tracks/$trackId/metadata") { cookie(cookie); json("{}") }.status)
    }

    @Test
    fun `canción no encontrada devuelve found false sin tocar nada`() = testServer(
        app = newJukebox(metadataFinder = MetadataFinder { _, _, _ -> null }),
    ) { app ->
        val src = FakeLibrarySource()
        src.add("x.mp3", meta = AudioMetadata(title = "Desconocida", artist = "Nadie"))
        app.librarySource = src
        app.scanNow(src)
        val trackId = app.tracks.search(TrackQuery(), 0, 10).items.single().id
        val cookie = client.adminCookie(app)
        val body = client.post("/api/v1/admin/tracks/$trackId/metadata") { cookie(cookie); json("{}") }.bodyJson()
        assertEquals("false", body["found"]!!.jsonPrimitive.content)
        assertEquals(0, body["tagsAdded"]!!.jsonArray.size)
    }

    @Test
    fun `busqueda en lote etiqueta una pista tras otra y deja el progreso`() = testServer(
        app = newJukebox(metadataFinder = MetadataFinder { artist, title, _ ->
            if (title == "Desconocida") null else RecordingMetadata(artist, title, 1999, listOf("Pop"))
        }),
    ) { app ->
        val src = FakeLibrarySource()
        src.add("a.mp3", meta = AudioMetadata(title = "Una", artist = "A"))
        src.add("b.mp3", meta = AudioMetadata(title = "Otra", artist = "B"))
        src.add("c.mp3", meta = AudioMetadata(title = "Desconocida", artist = "C"))
        app.librarySource = src
        app.scanNow(src)
        val cookie = client.adminCookie(app)
        val ids = app.tracks.search(TrackQuery(), 0, 10).items.map { it.id }

        val started = client.post("/api/v1/admin/tracks/batch/metadata") { cookie(cookie); json("""{"trackIds":$ids}""") }
        assertEquals(HttpStatusCode.Accepted, started.status)
        val first = started.bodyJson()
        assertEquals("RUNNING", first["state"]!!.jsonPrimitive.content)
        assertEquals(3, first["total"]!!.jsonPrimitive.int)

        val done = withTimeout(15_000) {
            var p = client.get("/api/v1/admin/tracks/batch/metadata") { cookie(cookie) }.bodyJson()
            while (p["state"]!!.jsonPrimitive.content == "RUNNING") {
                delay(100)
                p = client.get("/api/v1/admin/tracks/batch/metadata") { cookie(cookie) }.bodyJson()
            }
            p
        }
        assertEquals("DONE", done["state"]!!.jsonPrimitive.content)
        assertEquals(3, done["processed"]!!.jsonPrimitive.int)
        assertEquals(2, done["tagged"]!!.jsonPrimitive.int)
        assertEquals(1, done["notFound"]!!.jsonPrimitive.int)

        val tagged = app.tracks.search(TrackQuery(q = "una"), 0, 10).items.single()
        assertEquals(setOf("1990s", "Pop"), tagged.tags.map { it.name }.toSet())
    }

    @Test
    fun `entre variantes manda el titulo exacto y luego la primera publicacion`() {
        val body = """
            {"recordings":[
              {"id":"remix","score":100,"title":"Bohemian Rhapsody (Remix)","artist-credit":[{"name":"Queen"}],
               "first-release-date":"1997-01-01"},
              {"id":"tarde","score":100,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Queen"}],
               "first-release-date":"2011-01-01"},
              {"id":"original","score":100,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Queen"}],
               "first-release-date":"1975-10-31"}
            ]}
        """.trimIndent()
        val best = MusicBrainzFinder.pick(MusicBrainzFinder.parseSearch(body.toByteArray()), "Queen", "Bohemian Rhapsody")!!
        assertEquals("original", best["id"]!!.jsonPrimitive.content, "la remezcla no manda aunque tenga un año anterior")
        assertEquals(1975, MusicBrainzFinder.metadata(best)!!.year)
    }

    @Test
    fun `el año sale del grupo de ediciones con el titulo de la cancion`() {
        val body = """
            {"release-groups":[
              {"id":"recopilatorio","title":"Hips Don't Lie","first-release-date":"2018-04-06","primary-type":"Album"},
              {"id":"ep","title":"Hips Don't Lie","first-release-date":"2006-02-28","primary-type":"EP"},
              {"id":"variante","title":"Hips Don't Lie - Bamboo","first-release-date":"2005-05-05","primary-type":"Single"}
            ]}
        """.trimIndent()
        val g = MusicBrainzFinder.pickGroup(MusicBrainzFinder.parseGroups(body.toByteArray()), "Hips Don't Lie")!!
        assertEquals("ep", g["id"]!!.jsonPrimitive.content, "el título exacto más antiguo; la variante no casa")
    }

    @Test
    fun `el grupo original casa aunque el archivo añada palabras al titulo`() {
        val body = """
            {"release-groups":[
              {"id":"recopilacion","title":"I Say a Little Prayer","first-release-date":"2018-01-01","primary-type":"Album"},
              {"id":"single","title":"I Say a Little Prayer / See-Saw","first-release-date":"1968-08-02","primary-type":"Single"}
            ]}
        """.trimIndent()
        val g = MusicBrainzFinder.pickGroup(MusicBrainzFinder.parseGroups(body.toByteArray()), "I Say A Little Prayer For You")!!
        assertEquals("single", g["id"]!!.jsonPrimitive.content, "el sencillo de 1968 manda sobre la recopilación")
        assertTrue(
            MusicBrainzFinder.groupPhrases("I Say A Little Prayer For You").contains("\"i say a little prayer\""),
            "se buscan los prefijos del título",
        )
    }

    @Test
    fun `una recopilacion con el titulo de la cancion no cuenta como grupo original`() {
        val body = """
            {"release-groups":[
              {"id":"hits","title":"Respect (And Other Hits)","first-release-date":"2006-03-14","primary-type":"Album"},
              {"id":"single","title":"Respect / Dr. Feelgood","first-release-date":"2009-07-03","primary-type":"Single"}
            ]}
        """.trimIndent()
        val g = MusicBrainzFinder.pickGroup(MusicBrainzFinder.parseGroups(body.toByteArray()), "Respect")!!
        assertEquals("single", g["id"]!!.jsonPrimitive.content, "«Respect (And Other Hits)» no es el título de la canción")
    }

    @Test
    fun `prefiere la edicion del propio artista a una copia de recopilatorio`() {
        val body = """
            {"recordings":[
              {"id":"recopilatorio","score":100,"title":"Hips Don't Lie","artist-credit":[{"name":"Shakira"}],
               "first-release-date":"2000-01-01",
               "releases":[{"date":"2000-01-01","artist-credit":[{"name":"Various Artists"}],"release-group":{"id":"rg-comp"}}]},
              {"id":"original","score":100,"title":"Hips Don't Lie","artist-credit":[{"name":"Shakira"}],
               "first-release-date":"2006-05-24",
               "releases":[{"date":"2006-05-24","artist-credit":[{"name":"Shakira"}],"release-group":{"id":"rg-orig"}}]}
            ]}
        """.trimIndent()
        val best = MusicBrainzFinder.pick(MusicBrainzFinder.parseSearch(body.toByteArray()), "Shakira", "Hips Don't Lie")!!
        assertEquals("original", best["id"]!!.jsonPrimitive.content, "una fecha rara de recopilatorio no manda sobre la edición del artista")
        assertEquals(2006, MusicBrainzFinder.metadata(best)!!.year)
    }

    @Test
    fun `el artista casa por palabras completas`() {
        val body = """
            {"recordings":[
              {"id":"otro","score":100,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Queens of the Stone Age"}],
               "first-release-date":"1999-01-01"},
              {"id":"colaboracion","score":100,"title":"Bohemian Rhapsody","artist-credit":[{"name":"Queen","joinphrase":" & "},{"name":"David Bowie"}],
               "first-release-date":"1992-01-01"}
            ]}
        """.trimIndent()
        val best = MusicBrainzFinder.pick(MusicBrainzFinder.parseSearch(body.toByteArray()), "Queen", "Bohemian Rhapsody")!!
        assertEquals("colaboracion", best["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `parsea una respuesta sin grabaciones`() {
        val recordings = MusicBrainzFinder.parseSearch("""{"count":0,"recordings":[]}""".toByteArray())
        assertTrue(recordings.isEmpty())
        assertNull(MusicBrainzFinder.pick(recordings, "Queen", "Bohemian Rhapsody"))
    }
}
