// Formas de lo que el servidor manda a los clientes públicos (docs/api.md §2 y §4).

export type Track = { id: number; title: string; artist: string; album: string; durationMs: number; year?: number };
export type QItem = { track: Track; kind: string; score?: number; position?: number; startedAt?: number; delayed?: boolean };
export type QueueState = { current: QItem | null; next: QItem | null; pending: QItem[]; pendingTotal: number; serverTime: number };
export type SessionInfo = {
  serverTime: number;
  musicSession?: { id: number; themeName: string; description?: string };
  client: { cooldown: { intervalMs: number; remainingMs: number }; votes: { trackId: number; count: number }[] };
  ui: { showScores: boolean; filterCategories: string[] };
};
export type Playback = { status: string; track?: Track; positionMs: number; durationMs: number; serverTime: number };
/** Lo último que dijo el servidor sobre la reproducción y cuándo (reloj monótono local) lo recibimos. */
export type PlaybackAt = Playback & { at: number };
