package app.jukebox

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.jukebox.playback.PlayItem
import app.jukebox.playback.PlayerEngine
import app.jukebox.playback.PlayerEvent
import app.jukebox.playback.PlayerPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext

/**
 * ExoPlayer detrás de [PlayerEngine]. Se crea y se usa siempre desde el hilo principal (requisito de ExoPlayer).
 * Una sola pista cargada a la vez: la cola es de la base de datos, no de ExoPlayer (ADR-05).
 * Sin pruebas automáticas: requiere dispositivo (docs/deployment.md, matriz de verificación).
 */
class ExoPlayerEngine(context: Context) : PlayerEngine {
    private val flow = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = flow

    private val player: ExoPlayer = ExoPlayer.Builder(context)
        // handleAudioFocus=true: una llamada o notificación larga pausa; al volver el foco, ExoPlayer reanuda solo.
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()

    private var token = 0L // 0 = nada cargado; solo se toca desde el hilo principal
    private var started = false

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && !started && token != 0L) {
                    started = true
                    flow.tryEmit(PlayerEvent.Started(token))
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && token != 0L) {
                    val t = token
                    token = 0
                    flow.tryEmit(PlayerEvent.Ended(t))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val t = token
                token = 0
                if (t != 0L) flow.tryEmit(PlayerEvent.Failed(t, "${error.errorCodeName}: ${error.message ?: ""}".take(200)))
            }
        })
    }

    override suspend fun play(item: PlayItem) = onMain {
        token = item.token
        started = false
        player.setMediaItem(
            MediaItem.Builder().setUri(item.uri).setMediaMetadata(
                MediaMetadata.Builder().setTitle(item.title).setArtist(item.artist).setAlbumTitle(item.album).build(),
            ).build(),
        )
        player.prepare()
        player.playWhenReady = true
    }

    override suspend fun pause() = onMain { player.pause() }
    override suspend fun resume() = onMain { player.play() }

    override suspend fun stop() = onMain {
        token = 0
        player.stop()
        player.clearMediaItems()
    }

    override suspend fun position(): PlayerPosition? = onMain {
        if (token == 0L) null
        else PlayerPosition(player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET } ?: 0, player.playWhenReady)
    }

    suspend fun release() = onMain { player.release() }

    private suspend fun <T> onMain(block: () -> T): T = withContext(Dispatchers.Main.immediate) { block() }
}
