package app.jukebox

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.jukebox.persistence.ActiveVote
import app.jukebox.persistence.AppDatabase
import app.jukebox.persistence.configure
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Crea una base de datos con el esquema exportado de una versión anterior (`schemas/…/<n>.json`), con datos, y la abre con la
 * versión actual de Room: se ejecutan las migraciones y Room valida que el resultado es idéntico al esquema actual.
 */
class MigrationTest {
    private fun oldDb(version: Int, seed: (androidx.sqlite.SQLiteConnection) -> Unit): File {
        val json = Json.parseToJsonElement(File("schemas/app.jukebox.persistence.AppDatabase/$version.json").readText()).jsonObject["database"]!!.jsonObject
        val file = Files.createTempFile("jukebox-v$version", ".db").toFile().apply { deleteOnExit() }
        val c = BundledSQLiteDriver().open(file.absolutePath)
        try {
            for (e in json["entities"]!!.jsonArray.map { it.jsonObject }) {
                val table = e["tableName"]!!.jsonPrimitive.content
                c.execSQL(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                for (i in e["indices"]?.jsonArray.orEmpty()) c.execSQL(i.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            }
            for (q in json["setupQueries"]!!.jsonArray) c.execSQL(q.jsonPrimitive.content)
            seed(c)
            c.execSQL("PRAGMA user_version = $version")
        } finally {
            c.close()
        }
        return file
    }

    @Test
    fun `2 a 3 - los votos vigentes se conservan y un cliente ya puede tener varios`() = runBlocking<Unit> {
        // Esquema v2 (un voto vigente por cliente y sesión) con dos clientes votando; las FK no se aplican en una conexión nueva.
        val file = oldDb(2) { c ->
            c.execSQL("INSERT INTO active_vote(musicSessionId, clientIp, voteId, trackId, castAt) VALUES (1, '192.168.1.1', 11, 5, 100)")
            c.execSQL("INSERT INTO active_vote(musicSessionId, clientIp, voteId, trackId, castAt) VALUES (1, '192.168.1.2', 12, 5, 200)")
        }
        val db = Room.databaseBuilder<AppDatabase>(file.absolutePath).configure() // migra 2→3 y valida el esquema
        try {
            assertEquals(listOf(5L to 2), db.votes().scores(1).map { it.trackId to it.score })
            assertEquals(listOf(5L to 1), db.votes().activeOf(1, "192.168.1.1").map { it.trackId to it.score })
            // Lo nuevo: el mismo cliente con un segundo voto (otra pista y la misma).
            db.openHelperlessInsert()
            assertEquals(listOf(5L to 2, 6L to 1), db.votes().activeOf(1, "192.168.1.1").map { it.trackId to it.score }.sortedBy { it.first })
        } finally {
            db.close()
        }
    }

    private suspend fun AppDatabase.openHelperlessInsert() {
        // Los votos de la semilla no tienen pista/sesión padre: se desactivan las FK solo para este experimento.
        useWriterConnection { it.usePrepared("PRAGMA foreign_keys = OFF") { st -> st.step() } }
        votes().putActive(ActiveVote(1, "192.168.1.1", 13, 5, 300))
        votes().putActive(ActiveVote(1, "192.168.1.1", 14, 6, 400))
    }
}
