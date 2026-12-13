import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "../api/client";
import type { PlaybackAt, Playback, QueueState, SessionInfo } from "../api/types";
import { useEvents, type ServerEvent } from "./useEvents";

const POLL_MS = 10_000; // sin WebSocket se consulta el estado cada 10 s (docs/api.md §4)

/** Fuerza un repintado cada `ms`: los tiempos (cuenta atrás, progreso) se leen del reloj en cada pintado. */
export function useTick(ms = 1000) {
  const [, set] = useState(0);
  useEffect(() => { const t = setInterval(() => set((n) => n + 1), ms); return () => clearInterval(t); }, [ms]);
}

/**
 * Estado en vivo común a las pantallas públicas: sesión, cola y reproducción, mantenidos con el WebSocket y,
 * si éste cae, con consultas cada 10 s. `onEvent`/`onResync` permiten a cada pantalla refrescar lo suyo (catálogo, etiquetas…).
 */
export function useLive(extra?: { onEvent?: (e: ServerEvent) => void; onResync?: () => void }) {
  const [session, setSession] = useState<SessionInfo | null>(null);
  const sessionAt = useRef(0); // reloj monótono en que llegó `session`: `cooldown.remainingMs` cuenta desde ahí
  const [queue, setQueue] = useState<QueueState | null>(null);
  const [playback, setPlayback] = useState<PlaybackAt | null>(null);
  const [coverVer, setCoverVer] = useState(0); // cambia cuando el administrador asigna o quita una portada
  const extraRef = useRef(extra);
  extraRef.current = extra;

  // Varios eventos seguidos lanzan varias cargas: gana la última petición, una respuesta antigua no pisa a una más reciente.
  const seq = useRef({ session: 0, queue: 0, playback: 0 });
  const loadSession = useCallback(async () => {
    const id = ++seq.current.session;
    const s = await api<SessionInfo>("/session").catch(() => null);
    if (s && id === seq.current.session) { sessionAt.current = performance.now(); setSession(s); }
  }, []);
  const loadQueue = useCallback(() => {
    const id = ++seq.current.queue;
    api<QueueState>("/queue").then((q) => { if (id === seq.current.queue) setQueue(q); }, () => {});
  }, []);
  const loadPlayback = useCallback(() => {
    const id = ++seq.current.playback;
    api<Playback>("/playback").then((p) => { if (id === seq.current.playback) setPlayback({ ...p, at: performance.now() }); }, () => {});
  }, []);
  const reload = useCallback(() => { loadSession(); loadQueue(); loadPlayback(); }, [loadSession, loadQueue, loadPlayback]);
  const resync = useCallback(() => { reload(); extraRef.current?.onResync?.(); }, [reload]);
  const resyncRef = useRef(resync);
  resyncRef.current = resync;

  useEffect(() => { reload(); }, [reload]);

  const { connected } = useEvents("/api/v1/ws", true, resync, (e) => {
    // Los eventos de cola y reproducción llevan el estado completo; el resto son avisos para volver a pedir lo visible.
    // El estado completo de un evento es lo más reciente que hay: anula las cargas en vuelo.
    if (e.type === "queue.updated") { seq.current.queue++; setQueue(e.data as QueueState); }
    else if (e.type === "playback.updated") { seq.current.playback++; setPlayback({ ...(e.data as Playback), at: performance.now() }); }
    else if (e.type === "covers.updated") setCoverVer((v) => v + 1);
    else if (e.type === "votes.updated" || e.type === "session.updated" || e.type === "settings.updated") loadSession(); // un voto anulado reembolsa el intervalo
    extraRef.current?.onEvent?.(e);
  });

  useEffect(() => {
    if (connected) return;
    const t = setInterval(() => resyncRef.current(), POLL_MS);
    return () => clearInterval(t);
  }, [connected]);

  return { session, sessionAt, queue, playback, connected, coverVer, loadSession, loadQueue, loadPlayback };
}
