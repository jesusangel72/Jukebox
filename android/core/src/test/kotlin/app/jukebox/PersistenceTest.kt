package app.jukebox

import app.jukebox.admin.AttemptThrottle
import app.jukebox.admin.TokenBuckets
import app.jukebox.events.EventBus
import app.jukebox.persistence.AppState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PersistenceTest {
    @Test
    fun `room abre la bd en JVM y persiste`() = runBlocking {
        val db = newDb()
        db.appState().put(AppState(epoch = 7))
        assertEquals(7, db.appState().get()?.epoch)
        db.close()
    }

    @Test
    fun `escrituras concurrentes no corrompen`() = runBlocking {
        val db = newDb()
        (1..50).map { i -> async(kotlinx.coroutines.Dispatchers.Default) { db.appState().put(AppState(epoch = i.toLong())) } }.awaitAll()
        assertNotNull(db.appState().get())
        db.close()
    }

    @Test
    fun `DomainWriter confirma, revierte y publica eventos solo tras el commit`() = runBlocking {
        val app = newJukebox()
        val seen = mutableListOf<String>()
        val sub = app.events.public.subscribe()

        // Fallo a mitad: ni fila de auditoría ni evento.
        assertFailsWith<IllegalStateException> {
            app.writer.write {
                app.audit.record("t", "A")
                emit("test.event")
                error("boom")
            }
        }
        assertEquals(0, app.db.audit().count())
        assertTrue(sub.messages.tryReceive().isFailure)

        app.writer.write {
            app.audit.record("t", "B")
            emit("test.event")
        }
        assertEquals(1, app.db.audit().count())
        seen += sub.messages.tryReceive().getOrThrow()
        assertTrue(seen.single().contains("\"type\":\"test.event\"") && seen.single().contains("\"seq\":1"))
        app.db.close()
    }

    @Test
    fun `el cubo de fichas limita y se recupera con el reloj`() {
        val clock = FakeClock()
        val b = TokenBuckets(clock, capacity = 3, refillPerSec = 1.0)
        repeat(3) { assertEquals(0, b.tryTake("a")) }
        val wait = b.tryTake("a")
        assertTrue(wait in 1..1000)
        assertEquals(0, b.tryTake("otro")) // claves independientes
        clock.advance(1000)
        assertEquals(0, b.tryTake("a"))
    }

    @Test
    fun `el freno de fuerza bruta bloquea por IP y se levanta`() {
        val clock = FakeClock()
        val t = AttemptThrottle(clock, maxFailures = 3, lockMs = 60_000)
        repeat(2) { t.failure("1.1.1.1") }
        assertEquals(0, t.blockedForMs("1.1.1.1"))
        t.failure("1.1.1.1")
        assertEquals(60_000, t.blockedForMs("1.1.1.1"))
        assertEquals(0, t.blockedForMs("2.2.2.2")) // otra IP sigue libre
        clock.advance(60_001)
        assertEquals(0, t.blockedForMs("1.1.1.1"))
    }

    @Test
    fun `cada arranque tiene un epoch distinto`() {
        assertTrue(EventBus(FakeClock()).epoch != EventBus(FakeClock()).epoch)
    }
}
