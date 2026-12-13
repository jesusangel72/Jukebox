package app.jukebox.dev

import app.jukebox.playback.PlayItem
import app.jukebox.playback.PlayerEngine
import app.jukebox.playback.PlayerEvent
import app.jukebox.playback.PlayerPosition
import app.jukebox.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Motor de audio de mentira para el PC: cada pista “suena” [trackMs] (duración fija, así las pruebas son predecibles).
 * El controlador de reproducción que lo maneja es el real; solo falta el audio. No demuestra nada sobre ExoPlayer.
 */
class SimulatedPlayerEngine(private val clock: Clock, private val trackMs: Long) : PlayerEngine {
    private val flow = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<PlayerEvent> = flow

    private val lock = Any()
    private var token = 0L
    private var elapsed = 0L // lo ya sonado antes de la última reanudación
    private var runningSince: Long? = null // null = en pausa

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            delay(200)
            val ended = synchronized(lock) { if (token != 0L && elapsedNow() >= trackMs) token.also { token = 0 } else null }
            if (ended != null) flow.emit(PlayerEvent.Ended(ended))
        }
    }

    override suspend fun play(item: PlayItem) {
        synchronized(lock) { token = item.token; elapsed = 0; runningSince = clock.nowMs() }
        flow.emit(PlayerEvent.Started(item.token))
    }

    override suspend fun pause() = synchronized(lock) { elapsed = elapsedNow(); runningSince = null }
    override suspend fun resume() = synchronized(lock) { if (runningSince == null) runningSince = clock.nowMs() }
    override suspend fun stop() = synchronized(lock) { token = 0 }

    override suspend fun position(): PlayerPosition? = synchronized(lock) {
        if (token == 0L) null else PlayerPosition(minOf(elapsedNow(), trackMs), trackMs, runningSince != null)
    }

    private fun elapsedNow() = elapsed + (runningSince?.let { clock.nowMs() - it } ?: 0)
}
