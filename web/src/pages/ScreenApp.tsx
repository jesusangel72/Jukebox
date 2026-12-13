import { useEffect } from "react";
import { Cover } from "../components/Cover";
import { QrCode } from "../components/QrCode";
import { useLive, useTick } from "../hooks/useLive";
import { mmss, progressOf, statusLabel, votos } from "../lib/playback";
import "./screen.css";

const MAX_ROWS = 8; // lo que cabe en una pantalla de 16:9 sin desplazar: el resto se resume en «y N más»

/**
 * Pantalla del local (`/proximas`): solo lo que suena y lo que viene. Pensada para un televisor o monitor encendido todo el
 * rato, sin interacción: no se vota desde aquí y no hay nada que pulsar. Se actualiza sola por el WebSocket.
 */
const joinUrl = location.origin;
const joinable = !/^(localhost|127\.|\[::1\])/.test(location.hostname); // en el propio anfitrión (localhost) la dirección no sirve a los móviles

export default function ScreenApp() {
  const { session, queue, playback, connected, coverVer } = useLive();
  useTick(1000);
  useEffect(() => { document.title = "Próximas Canciones"; }, []);

  const { current, duration, position } = progressOf(queue, playback);
  const party = session?.musicSession;
  const showScores = session?.ui.showScores ?? true;
  const status = playback?.status;
  // La reservada (`next`) va aparte de `pending` en la API y es la primera en sonar: tiene que salir la primera de la lista.
  const upcoming = [...(queue?.next ? [queue.next] : []), ...(queue?.pending ?? [])];
  const rows = upcoming.slice(0, MAX_ROWS);
  const hasQueue = upcoming.length > 0;
  const more = (queue?.pendingTotal ?? 0) + (queue?.next ? 1 : 0) - rows.length;

  return (
    <div className="screen">
      <h1 className="sr-only">Próximas Canciones</h1>

      {!party ? (
        <p className="idle">{session ? "Ahora mismo no hay ninguna fiesta activa." : "Cargando…"}</p>
      ) : (
        <main>
          <section aria-label="Sonando ahora" className="now">
            {current ? (
              <>
                <Cover track={current} ver={coverVer} className="now-cover" />
                <div className="info">
                  <h2>Sonando ahora</h2>
                  <p className="title">{current.title}</p>
                  <p className="artist">{current.artist}{current.year ? ` · ${current.year}` : ""}</p>
                  {duration > 0 && (
                    <p className="progress">
                      <progress max={duration} value={position} aria-label="Progreso de la canción" />
                      <span aria-hidden="true">{mmss(position)} / {mmss(duration)}</span>
                    </p>
                  )}
                  {status && status !== "PLAYING" && <p className="status">{statusLabel(status, hasQueue)}</p>}
                </div>
              </>
            ) : (
              <div className="info">
                <h2>Sonando ahora</h2>
                <p className="title">Nada sonando</p>
                {status && status !== "PLAYING" && <p className="status">{statusLabel(status, hasQueue)}</p>}
              </div>
            )}
          </section>

          <section aria-label="Próximas canciones" className="next">
            <h2>Próximas</h2>
            {rows.length > 0 ? (
              <ol>
                {rows.map((it, i) => (
                  <li key={it.track.id + "-" + it.position}>
                    <span className="n" aria-hidden="true">{i + 1}</span>
                    <Cover track={it.track} ver={coverVer} className="thumb" />
                    <span className="text">
                      <strong>{it.track.title}</strong>
                      <small>{it.track.artist}</small>
                    </span>
                    {it.kind === "AUTOFILL"
                      ? <span className="votes">Aleatoria</span>
                      : showScores && it.score != null && <span className="votes">{votos(it.score)}</span>}
                  </li>
                ))}
              </ol>
            ) : <p className="empty">La cola está vacía. ¡Vota desde tu móvil!</p>}
            {more > 0 && <p className="more">… y {more} más</p>}
            {joinable && (
              <div className="join">
                <QrCode text={joinUrl} label={`Código QR para votar en ${joinUrl}`} />
                <p>Vota desde tu móvil<br /><strong>{joinUrl.replace(/^https?:\/\//, "")}</strong></p>
              </div>
            )}
          </section>
        </main>
      )}

      {!connected && <p className="offline" role="status">Sin conexión con el servidor. Reintentando…</p>}
    </div>
  );
}
