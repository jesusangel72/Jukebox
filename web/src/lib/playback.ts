import type { PlaybackAt, QueueState } from "../api/types";

export const mmss = (ms: number) => `${Math.floor(ms / 60000)}:${String(Math.floor((ms % 60000) / 1000)).padStart(2, "0")}`;

export const STATUS_LABEL: Record<string, string> = {
  PLAYING: "Sonando",
  PAUSED: "En pausa",
  LOADING: "Cargando…",
  INTERRUPTED: "Interrumpida",
  IDLE: "Esperando canciones",
  STOPPED: "Reproductor detenido",
};

/**
 * Posición y duración de lo que suena. La posición que manda el servidor es la de su `serverTime`: se extrapola con el reloj
 * monótono local mientras el estado es `PLAYING`, así que no depende de que el móvil tenga la hora bien. Hay que llamarla
 * en cada pintado (no cachear): lee el reloj.
 */
export function progressOf(queue: QueueState | null, playback: PlaybackAt | null) {
  const current = queue?.current?.track;
  const sameTrack = playback?.track?.id === current?.id;
  const duration = (sameTrack ? playback?.durationMs : 0) || current?.durationMs || 0;
  const position = sameTrack && playback
    ? Math.min(duration, playback.positionMs + (playback.status === "PLAYING" ? Math.max(0, performance.now() - playback.at) : 0))
    : 0;
  return { current, duration, position };
}

/** «1 voto» / «3 votos». */
export const votos = (n: number) => `${n} ${n === 1 ? "voto" : "votos"}`;

/**
 * Texto del estado del reproductor. `IDLE` con cola es «no hay audio todavía» (cargando o sin motor) y sin cola es «nada que poner»:
 * con el mismo texto el local no sabría si falta música o falla el teléfono.
 */
export function statusLabel(status: string, hasQueue: boolean) {
  if (status === "IDLE") return hasQueue ? "Preparando la siguiente canción…" : "Cola vacía: esperando votos";
  return STATUS_LABEL[status] ?? status;
}
