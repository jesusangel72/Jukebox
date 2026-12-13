import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "../../api/client";
import { useEvents } from "../../hooks/useEvents";
import { useTick } from "../../hooks/useLive";
import { mmss, statusLabel } from "../../lib/playback";

type Playback = {
  status: string;
  desired: string;
  track?: { title: string; artist: string };
  positionMs: number;
  durationMs: number;
  alert?: string;
};

const PLAYBACK: Record<string, string> = {
  STOPPED: "Detenido", PAUSED: "En pausa", LOADING: "Cargando…",
  PLAYING: "Sonando", INTERRUPTED: "Interrumpido por el sistema (llamada u otra app); se reintenta solo",
};

/**
 * Estado del reproductor y sus controles (pausar, reanudar, detener). Se actualiza solo por el canal de administración;
 * `hasQueue` distingue «cola vacía» de «preparando la siguiente» cuando no suena nada; `onChanged` avisa a la página que lo contiene para que recargue lo suyo tras una orden; `skip` añade «Saltar» (la Cola ya lo tiene junto a la canción).
 */
export function PlayerControls({ onChanged, skip = false, hasQueue = false }: { onChanged?: () => void; skip?: boolean; hasQueue?: boolean }) {
  const [pb, setPb] = useState<(Playback & { at: number }) | null>(null);
  const [error, setError] = useState<string | null>(null);
  useTick(1000);

  // Varios eventos seguidos lanzan varias cargas; una respuesta antigua no debe pisar a la más reciente.
  const seq = useRef(0);
  const load = useCallback(() => {
    const id = ++seq.current;
    api<Playback>("/admin/playback").then((p) => { if (id === seq.current) setPb({ ...p, at: performance.now() }); }, () => {});
  }, []);
  useEffect(load, [load]);
  useEvents("/api/v1/admin/ws", true, load, (e) => {
    if (e.type === "playback.updated" || e.type === "admin.status.updated" || e.type === "queue.updated") load();
  });

  const run = async (fn: () => Promise<unknown>) => {
    setError(null);
    try { await fn(); load(); onChanged?.(); } catch (e) { setError(e instanceof ApiError ? e.message : "Error de red"); }
  };

  // La posición que manda el servidor es la de su instante: se extrapola mientras suena.
  const position = pb ? Math.min(pb.durationMs || Infinity, pb.positionMs + (pb.status === "PLAYING" ? performance.now() - pb.at : 0)) : 0;
  return (
    <section aria-label="Reproductor">
      <h3>Reproductor</h3>
      <p role="status">
        {pb ? PLAYBACK[pb.status] ?? statusLabel(pb.status, hasQueue) : "…"}
        {pb?.track && pb.status !== "STOPPED" && <> · {pb.track.title} <small>{mmss(position)} / {mmss(pb.durationMs)}</small></>}
      </p>
      {pb?.track && pb.status !== "STOPPED" && pb.durationMs > 0 && <progress className="bar" max={pb.durationMs} value={position} aria-label="Progreso de la canción" />}
      {pb?.alert && <p role="alert" className="error">{pb.alert}</p>}
      {error && <p role="alert" className="error">{error}</p>}
      <p className="row">
        {pb?.desired === "PLAYING"
          ? <button className="primary" onClick={() => run(() => api("/admin/playback/pause", { method: "POST" }))}>Pausar</button>
          : <button className="primary" onClick={() => run(() => api("/admin/playback/resume", { method: "POST" }))}>{pb?.desired === "STOPPED" ? "Reproducir" : "Reanudar"}</button>}
        {pb?.desired !== "STOPPED" && <button onClick={() => confirm("Se descarta la canción actual. ¿Detener?") && run(() => api("/admin/playback/stop", { method: "POST" }))}>Detener</button>}
        {skip && pb?.track && pb.status !== "STOPPED" && <button onClick={() => confirm("Se salta la canción actual. ¿Continuar?") && run(() => api("/admin/playback/skip", { method: "POST" }))}>Saltar</button>}
      </p>
    </section>
  );
}
