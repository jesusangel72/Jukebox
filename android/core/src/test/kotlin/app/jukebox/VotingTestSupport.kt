package app.jukebox

import app.jukebox.library.TrackQuery
import app.jukebox.persistence.QueueEntry
import app.jukebox.settings.AppSettings
import app.jukebox.themes.ActivateRequest
import app.jukebox.themes.RuleDto
import app.jukebox.themes.ThemeRequest
import app.jukebox.themes.Transition
import app.jukebox.voting.VoteResult

/** Jukebox con una biblioteca de [tracks] canciones (“Tema 01”…, artistas distintos) y una sesión activa que las incluye todas. */
class VEnv(val app: Jukebox, val clock: FakeClock, val src: FakeLibrarySource, val themeId: Long)

suspend fun venv(tracks: Int = 12, busy: Boolean = true, settings: AppSettings.() -> AppSettings = { this }): VEnv {
    val clock = FakeClock()
    val app = newJukebox(clock = clock).also { it.start() }
    val wanted = AppSettings().settings()
    app.settings.update(wanted.copy(autofill = false)) // sin autorrelleno mientras se prepara el escenario
    return populate(app, clock, tracks).also {
        // “Ocupada”: la última canción está sonando, así que los votos no provocan una reserva inmediata.
        if (busy) app.queue.addAdmin(it.id("Tema %02d".format(tracks)), "NOW", true)
        app.settings.update(wanted)
    }
}

suspend fun populate(app: Jukebox, clock: FakeClock, tracks: Int): VEnv {
    val src = FakeLibrarySource()
    for (i in 1..tracks) src.add("t/$i.mp3", meta = meta("Tema %02d".format(i), "Artista $i", "Álbum", 1985, "Rock", durationMs = 180_000))
    app.scanNow(src)
    val theme = app.themes.create(ThemeRequest("Todo", rules = listOf(RuleDto("INCLUDE", "ALL_LIBRARY")))).id
    val v = VEnv(app, clock, src, theme)
    v.activate()
    return v
}

suspend fun VEnv.activate(theme: Long = themeId, transition: Transition = Transition()) =
    app.sessions.activate(ActivateRequest(theme, app.themes.preview(theme, "VOTABLE", 0, 1).previewHash, transition))

suspend fun VEnv.id(title: String) = app.tracks.search(TrackQuery(q = title), 0, 5).items.single().id

suspend fun VEnv.vote(ip: String, title: String, key: String? = null): VoteResult = app.voting.cast(ip, id(title), key)

/** Reserva la siguiente y la hace sonar (lo que hará el controlador de reproducción). */
suspend fun VEnv.playNext(): QueueEntry {
    val e = app.queue.reserveNext() ?: error("no hay nada que reservar")
    return app.queue.start(e.id)
}

suspend fun VEnv.finishCurrent() = app.queue.finish(app.db.queue().playing()!!.id)

suspend fun VEnv.titleOf(trackId: Long) = app.db.tracks().get(trackId)!!.title

suspend fun VEnv.session() = app.sessions.current()!!

/** IPs de prueba: 192.168.1.<n>. */
fun ip(n: Int) = "192.168.1.$n"

const val TEN_MIN = 600_000L
