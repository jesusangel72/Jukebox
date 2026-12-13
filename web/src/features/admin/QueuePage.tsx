import { ScrollTable } from "./ScrollTable";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "../../api/client";
import { useEvents } from "../../hooks/useEvents";
import { votos } from "../../lib/playback";
import { PlayerControls } from "./PlayerControls";
import type { Page, Track } from "./types";

const msg = (e: unknown) => (e instanceof ApiError ? e.message : "Error de red");

type QTrack = { id: number; title: string; artist: string; album: string; durationMs: number; year?: number };
type QItem = { track: QTrack; kind: string; score?: number; position?: number; startedAt?: number; delayed?: boolean; entryId?: number; lane?: string; status?: string; outsideCatalog?: boolean };
type QueueState = { current: QItem | null; next: QItem | null; pending: QItem[]; pendingTotal: number };
type Played = { entryId: number; track: QTrack; kind: string; status: string; endReason?: string; votes?: number };
type AdminQueue = { state: QueueState; history: Played[] };

const KIND: Record<string, string> = { VOTED: "Voto", ADMIN: "Manual", AUTOFILL: "Autorrelleno" };
const STATUS: Record<string, string> = { PLAYED: "Sonó", SKIPPED: "Saltada", FAILED: "Falló" };
const REASON: Record<string, string> = {
  ADMIN_SKIP: "saltada por el administrador", ADMIN_STOP: "detenida por el administrador", ADMIN_PLAY_NOW: "interrumpida por «reproducir ahora»", ADMIN_REMOVED: "retirada",
  SESSION_CHANGED: "cambio de temática", CATALOG_CHANGED: "salió del catálogo", TRACK_UNAVAILABLE: "pista no disponible", RESTART: "reinicio",
};

function Row({ item, label }: { item: QItem; label?: string }) {
  return (
    <>
      {label && <strong>{label}: </strong>}
      {item.track.title} <small>· {item.track.artist}</small>
      <span className={`badge${item.kind === "ADMIN" ? "" : ""}`}>{KIND[item.kind] ?? item.kind}</span>
      {item.score != null && <span className="badge">{votos(item.score)}</span>}
      {item.delayed && <span className="badge warn">espera su turno</span>}
      {item.outsideCatalog && <span className="badge warn">fuera del catálogo</span>}
    </>
  );
}

export function QueuePage() {
  const [data, setData] = useState<AdminQueue | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [q, setQ] = useState("");
  const [results, setResults] = useState<Track[]>([]);

  const seq = useRef(0); // una respuesta antigua no pisa a la última
  const load = useCallback(() => {
    const id = ++seq.current;
    api<AdminQueue>("/admin/queue").then((d) => { if (id === seq.current) setData(d); }, (e) => setError(msg(e)));
  }, []);
  useEffect(load, [load]);
  useEvents("/api/v1/admin/ws", true, load, (e) => {
    if (e.type === "queue.updated" || e.type === "session.updated" || e.type === "playback.updated" || e.type === "admin.status.updated") load();
  });

  useEffect(() => {
    if (q.trim().length < 2) { setResults([]); return; }
    const t = setTimeout(() => {
      api<Page<Track>>(`/admin/tracks?q=${encodeURIComponent(q)}&available=true&blocked=false&pageSize=8`).then((p) => setResults(p.items), () => {});
    }, 300);
    return () => clearTimeout(t);
  }, [q]);

  const run = async (fn: () => Promise<unknown>) => { setError(null); try { await fn(); load(); } catch (e) { setError(msg(e)); } };
  const add = (trackId: number, mode: "END" | "PRIORITY" | "NOW") => {
    if (mode === "NOW" && !confirm("Esto interrumpe la canción que suena ahora. ¿Continuar?")) return;
    run(() => api("/admin/queue", { method: "POST", body: { trackId, mode, confirm: mode === "NOW" } }));
  };

  const s = data?.state;
  return (
    <>
      <h2>Cola</h2>
      {error && <p role="alert" className="error">{error}</p>}
      <PlayerControls onChanged={load} hasQueue={!!(s?.next || s?.pending.length)} />

      <section aria-label="Sonando y siguiente">
        <p>
          {s?.current ? <Row item={s.current} label="Suena" /> : <em>No suena nada.</em>}{" "}
          {s?.current && <button onClick={() => confirm("Se salta la canción actual. ¿Continuar?") && run(() => api("/admin/playback/skip", { method: "POST" }))}>Saltar</button>}
        </p>
        <p>{s?.next ? <Row item={s.next} label="Siguiente (reservada)" /> : <em>Sin siguiente reservada.</em>}
          {s?.next?.kind === "ADMIN" && <> <button onClick={() => run(() => api(`/admin/queue/${s.next!.entryId}`, { method: "DELETE" }))}>Retirar</button></>}
        </p>
      </section>

      <section aria-label="Pendientes">
        <h3>Pendientes ({s?.pendingTotal ?? 0})</h3>
        <p><small>Orden: manuales con prioridad → votadas (más votos primero) → manuales «al final» → autorrelleno.</small></p>
        {s && s.pending.length === 0 ? <p>La cola está vacía.</p> : (
          <ol>
            {s?.pending.map((it) => (
              <li key={(it.entryId ?? "v") + "-" + it.track.id}>
                <Row item={it} />{" "}
                {it.entryId != null && (
                  <>
                    <button aria-label={`Subir ${it.track.title}`} onClick={() => run(() => api(`/admin/queue/${it.entryId}/move`, { method: "POST", body: { direction: "UP" } }))}>↑</button>
                    <button aria-label={`Bajar ${it.track.title}`} onClick={() => run(() => api(`/admin/queue/${it.entryId}/move`, { method: "POST", body: { direction: "DOWN" } }))}>↓</button>
                    <button aria-label={`Retirar ${it.track.title}`} onClick={() => run(() => api(`/admin/queue/${it.entryId}`, { method: "DELETE" }))}>Retirar</button>
                  </>
                )}
              </li>
            ))}
          </ol>
        )}
      </section>

      <section aria-label="Añadir a la cola">
        <h3>Añadir una canción</h3>
        <label>Buscar<input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder="título, artista o álbum (2 letras mínimo)" /></label>
        {results.length > 0 && (
          <ScrollTable label="Resultados de la búsqueda">
            <tbody>
              {results.map((t) => (
                <tr key={t.id}>
                  <td>{t.title}<br /><small>{t.artist}</small></td>
                  <td className="actions">
                    <button aria-label={`Al final ${t.title}`} onClick={() => add(t.id, "END")}>Al final</button>
                    <button aria-label={`Con prioridad ${t.title}`} onClick={() => add(t.id, "PRIORITY")}>Con prioridad</button>
                    <button aria-label={`Ahora ${t.title}`} onClick={() => add(t.id, "NOW")}>Reproducir ahora</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </ScrollTable>
        )}
      </section>

      <section aria-label="Historial de reproducción">
        <h3>Historial</h3>
        {data && data.history.length === 0 ? <p>Todavía no ha sonado nada.</p> : (
          <ScrollTable label="Historial de reproducción">
            <thead><tr><th>Canción</th><th>Origen</th><th>Resultado</th></tr></thead>
            <tbody>
              {data?.history.map((h) => (
                <tr key={h.entryId}>
                  <td>{h.track.title}<br /><small>{h.track.artist}</small></td>
                  <td>{KIND[h.kind] ?? h.kind}{h.votes ? ` · ${votos(h.votes)}` : ""}</td>
                  <td>{STATUS[h.status] ?? h.status}{h.endReason ? ` (${REASON[h.endReason] ?? h.endReason})` : ""}</td>
                </tr>
              ))}
            </tbody>
          </ScrollTable>
        )}
      </section>
    </>
  );
}
