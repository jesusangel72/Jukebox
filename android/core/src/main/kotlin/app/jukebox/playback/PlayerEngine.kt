package app.jukebox.playback

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Lo que el motor necesita para sonar. `token` es el id de la entrada de cola: los eventos viejos se descartan por él. */
data class PlayItem(val token: Long, val uri: String, val title: String, val artist: String, val album: String, val durationMs: Long)

sealed interface PlayerEvent {
    val token: Long

    /** El audio está sonando de verdad (no solo preparado). */
    data class Started(override val token: Long) : PlayerEvent
    data class Ended(override val token: Long) : PlayerEvent
    data class Failed(override val token: Long, val message: String) : PlayerEvent
}

/** `playWhenReady=false` con algo cargado y sin que el administrador haya pausado = interrumpido por el sistema (foco de audio). */
data class PlayerPosition(val positionMs: Long, val durationMs: Long, val playWhenReady: Boolean)

/**
 * Único punto de contacto con el audio: ExoPlayer en Android, un motor falso en pruebas y en el dev-server.
 * Solo reproduce lo que se le pide; no sabe de colas ni de votos.
 */
interface PlayerEngine {
    val events: Flow<PlayerEvent>

    /** Sustituye lo que hubiera cargado y empieza a sonar. */
    suspend fun play(item: PlayItem)
    suspend fun pause()
    suspend fun resume()

    /** Descarga lo cargado. No emite eventos. */
    suspend fun stop()

    /** `null` si no hay nada cargado. */
    suspend fun position(): PlayerPosition?
}

/** Motor por defecto de un [app.jukebox.Jukebox] sin anfitrión de audio: toda reproducción falla con un motivo claro. */
object NoPlayerEngine : PlayerEngine {
    override val events: Flow<PlayerEvent> = emptyFlow()
    override suspend fun play(item: PlayItem) = throw IllegalStateException("No hay motor de audio")
    override suspend fun pause() = Unit
    override suspend fun resume() = Unit
    override suspend fun stop() = Unit
    override suspend fun position(): PlayerPosition? = null
}
