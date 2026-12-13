package app.jukebox

import app.jukebox.events.EventStream
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

private suspend fun ReceiveChannel<Frame>.next(): JsonObject = withTimeout(5_000) {
    Json.parseToJsonElement((receive() as Frame.Text).readText()).jsonObject
}

class WebSocketTest {
    private fun ApplicationTestBuilder.wsClient() = createClient { install(WebSockets) }

    @Test
    fun `hello, orden de eventos y canal publico sin eventos admin`() = testServer { app ->
        app.state.register("contador") { buildJsonObject { put("n", 0) } }
        wsClient().webSocket("/api/v1/ws") {
            val hello = incoming.next()
            assertEquals("hello", hello["type"]!!.jsonPrimitive.content)
            assertEquals(app.events.epoch, hello["epoch"]!!.jsonPrimitive.content)
            assertEquals(0, hello["seq"]!!.jsonPrimitive.long)

            app.writer.write { emit("votes.updated", buildJsonObject { put("a", 1) }) }
            app.writer.write { emit("admin.status.updated", adminOnly = true) } // no debe llegar
            app.writer.write { emit("queue.updated", buildJsonObject { put("b", 2) }) }

            val e1 = incoming.next()
            val e2 = incoming.next()
            assertEquals("votes.updated", e1["type"]!!.jsonPrimitive.content)
            assertEquals(1, e1["seq"]!!.jsonPrimitive.long)
            assertEquals("queue.updated", e2["type"]!!.jsonPrimitive.content)
            assertEquals(2, e2["seq"]!!.jsonPrimitive.long, "el canal público no ve huecos por eventos admin")
            assertEquals(2, app.events.admin.currentSeq - 1, "el canal admin sí cuenta los tres")
        }
    }

    @Test
    fun `tras reconectar el hello y el estado coinciden con lo publicado mientras estaba desconectado`() = testServer { app ->
        var counter = 0
        app.state.register("contador") { buildJsonObject { put("n", counter) } }
        val ws = wsClient()

        var lastSeq = -1L
        ws.webSocket("/api/v1/ws") {
            incoming.next()
            counter = 1; app.writer.write { emit("tick", buildJsonObject { put("n", 1) }) }
            lastSeq = incoming.next()["seq"]!!.jsonPrimitive.long
            close()
        }
        assertEquals(1, lastSeq)

        // Mientras el cliente no está conectado ocurren dos cambios.
        counter = 2; app.writer.write { emit("tick", buildJsonObject { put("n", 2) }) }
        counter = 3; app.writer.write { emit("tick", buildJsonObject { put("n", 3) }) }

        ws.webSocket("/api/v1/ws") {
            val hello = incoming.next()
            val helloSeq = hello["seq"]!!.jsonPrimitive.long
            assertTrue(helloSeq - lastSeq > 1, "el cliente detecta el hueco y debe pedir /state")
            val state = Json.parseToJsonElement(client.get("/api/v1/state").bodyText()).jsonObject
            assertEquals(helloSeq, state["seq"]!!.jsonPrimitive.long)
            assertEquals(3, state["contador"]!!.jsonObject["n"]!!.jsonPrimitive.long)
            assertEquals(app.events.epoch, state["epoch"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `el canal de administracion exige sesion de administrador`() = testServer { app ->
        val ws = wsClient()
        assertFailsWith<Exception> { ws.webSocket("/api/v1/admin/ws") { incoming.next() } }
        assertFailsWith<Exception> { ws.webSocket("/api/v1/admin/ws", { header("Cookie", "admin_session=falsa") }) { incoming.next() } }

        val cookie = client.adminCookie(app)
        ws.webSocket("/api/v1/admin/ws", { header("Cookie", cookie) }) {
            assertEquals("hello", incoming.next()["type"]!!.jsonPrimitive.content)
            app.writer.write { emit("admin.status.updated", adminOnly = true) }
            assertEquals("admin.status.updated", incoming.next()["type"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `el origen cruzado no puede abrir un WebSocket`() = testServer {
        assertFailsWith<Exception> { wsClient().webSocket("/api/v1/ws", { header("Origin", "http://evil.example") }) { incoming.next() } }
    }

    @Test
    fun `tope de conexiones por IP`() = testServer(newJukebox(limits = ServerLimits(maxWsPerIp = 2))) { app ->
        val ws = wsClient()
        val ip = "192.168.1.90"
        ws.webSocket("/api/v1/ws", { fromIp(ip) }) {
            incoming.next()
            ws.webSocket("/api/v1/ws", { fromIp(ip) }) {
                incoming.next()
                // La tercera conexión de la misma IP se cierra con TRY_AGAIN_LATER.
                ws.webSocket("/api/v1/ws", { fromIp(ip) }) {
                    val closed = withTimeout(15_000) { closeReason.await() }
                    assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, closed?.code)
                }
                // Otra IP sí puede conectar.
                ws.webSocket("/api/v1/ws", { fromIp("192.168.1.91") }) { assertEquals("hello", incoming.next()["type"]!!.jsonPrimitive.content) }
            }
        }
        withTimeout(15_000) { while (app.events.public.subscriberCount > 0) kotlinx.coroutines.delay(20) } // el cierre es asíncrono
    }

    @Test
    fun `un suscriptor lento se desconecta en vez de bloquear al resto`() {
        val stream = EventStream("e", FakeClock(), bufferSize = 4)
        val slow = stream.subscribe()
        val fast = stream.subscribe()
        repeat(10) {
            stream.publish("t", buildJsonObject { put("i", it) })
            fast.messages.tryReceive() // el rápido va drenando
        }
        assertEquals(1, stream.subscriberCount)
        assertTrue(slow.messages.isClosedForSend)
    }
}
