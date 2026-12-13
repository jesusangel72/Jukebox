import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "../../api/client";
import { useEvents } from "../../hooks/useEvents";
import { votos } from "../../lib/playback";
import { AUDIT_LABEL, auditDetail } from "./audit";
import { ScrollTable } from "./ScrollTable";
import { PlayerControls } from "./PlayerControls";

type Status = { uptimeMs: number; db: string; connections: { public: number; admin: number; publicIps: number } };
type Audit = { total: number; page: number; pageSize: number; items: { id: number; at: number; actor: string; action: string; target?: string; details?: string }[] };
type Session = { themeName: string; startedAt: number; selected: number; votable: number };
type Current = { session: Session | null; pending?: { added: number; removed: number } };
type Library = { source: string; tracks: number; available: number; unavailable: number };
type Covers = { albums: number; withCover: number; notFound: number; pending: number; running: boolean; onlineEnabled: boolean };
type QItem = { track: { title: string; artist: string }; kind: string; score?: number };
type Queue = { state: { current: QItem | null; next: QItem | null; pending: QItem[]; pendingTotal: number } };
type Scan = { state: string; processed: number; total: number };

const AUDIT_PAGE = 10;
const KIND: Record<string, string> = { VOTED: "voto", ADMIN: "manual", AUTOFILL: "aleatoria" };

const uptime = (ms: number) => {
  const m = Math.floor(ms / 60000);
  return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${m % 60} min`;
};

/**
 * Panel de control: de un vistazo qué suena, qué fiesta hay, cómo va la cola y la biblioteca, el estado del servidor y la
 * auditoría. Todo se recarga al llegar eventos del canal de administración (con un mínimo de 400 ms entre cargas) y cada 5 s.
 */
export function Dashboard({ onLogout, onNavigate }: { onLogout: () => void; onNavigate: (tab: string) => void }) {
  const [status, setStatus] = useState<Status | null>(null);
  const [current, setCurrent] = useState<Current | null>(null);
  const [lib, setLib] = useState<Library | null>(null);
  const [covers, setCovers] = useState<Covers | null>(null);
  const [scan, setScan] = useState<Scan | null>(null);
  const [queue, setQueue] = useState<Queue | null>(null);
  const [audit, setAudit] = useState<Audit | null>(null);
  const [auditPage, setAuditPage] = useState(0);
  const last = useRef(0);

  const seq = useRef(0);
  const load = useCallback(async () => {
    last.current = Date.now();
    const id = ++seq.current;
    const latest = <T,>(set: (v: T) => void) => (v: T) => { if (id === seq.current) set(v); }; // una carga antigua no pisa a la última
    const results = await Promise.allSettled([
      api<Status>("/admin/status").then(latest(setStatus)),
      api<Current>("/admin/sessions/current").then(latest(setCurrent)),
      api<Library>("/admin/library").then(latest(setLib)),
      api<Covers>("/admin/covers").then(latest(setCovers)),
      api<Scan>("/admin/library/scan").then(latest(setScan)),
      api<Queue>("/admin/queue").then(latest(setQueue)),
      api<Audit>(`/admin/audit?page=${auditPage}&pageSize=${AUDIT_PAGE}`).then(latest(setAudit)),
    ]);
    if (results.some((r) => r.status === "rejected" && r.reason instanceof ApiError && r.reason.status === 401)) onLogout();
  }, [onLogout, auditPage]);

  useEffect(() => { load(); const t = setInterval(load, 5000); return () => clearInterval(t); }, [load]);
  const { connected } = useEvents("/api/v1/admin/ws", true, load, () => {
    if (Date.now() - last.current > 400) load();
  });

  const s = queue?.state;
  const pages = audit ? Math.max(1, Math.ceil(audit.total / AUDIT_PAGE)) : 1;
  return (
    <>
      <h2>Panel</h2>
      <div className="dash">
        <div className="card player">
          <PlayerControls skip hasQueue={!!(s?.next || s?.pending.length)} />
          <p>
            {s?.current ? <>Suena: <strong>{s.current.track.title}</strong> <small>· {s.current.track.artist}</small></> : <em>No suena nada.</em>}
            <br />
            {s?.next ? <>Siguiente: <strong>{s.next.track.title}</strong> <small>· {s.next.track.artist}</small></> : <em>Sin siguiente reservada.</em>}
          </p>
        </div>

        <section aria-label="Fiesta" className="card">
          <h3>Fiesta</h3>
          {current?.session ? (
            <>
              <p><strong>{current.session.themeName}</strong><br />
                <small>desde las {new Date(current.session.startedAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })} · {current.session.votable} canciones votables</small></p>
              {current.pending && (current.pending.added > 0 || current.pending.removed > 0) && (
                <p role="status" className="badge warn">Cambios sin aplicar: +{current.pending.added} −{current.pending.removed}</p>
              )}
            </>
          ) : <p>No hay ninguna fiesta activa.</p>}
          <p><a href="#tematicas" onClick={(e) => { e.preventDefault(); onNavigate("tematicas"); }}>{current?.session ? "Gestionar temáticas" : "Elegir una temática"}</a></p>
        </section>

        <section aria-label="Cola" className="card">
          <h3>Cola ({s?.pendingTotal ?? 0})</h3>
          {s && s.pending.length > 0 ? (
            <ol>{s.pending.slice(0, 3).map((it, i) => (
              <li key={i}>{it.track.title} <small>· {it.track.artist} · {KIND[it.kind] ?? it.kind}{it.score != null ? ` · ${votos(it.score)}` : ""}</small></li>
            ))}</ol>
          ) : <p>La cola está vacía.</p>}
          <p><a href="#cola" onClick={(e) => { e.preventDefault(); onNavigate("cola"); }}>Ver la cola</a></p>
        </section>

        <section aria-label="Discoteca" className="card">
          <h3>Discoteca</h3>
          {lib ? (
            <p>
              <strong>{lib.available}</strong> disponibles · <strong>{lib.unavailable}</strong> desaparecidas · {lib.tracks} en total
              <br /><small>{lib.source ? `Carpeta: ${lib.source}` : "Sin carpeta: se elige en el teléfono anfitrión"}</small>
              {scan?.state === "RUNNING" && <><br /><progress value={scan.processed} max={Math.max(scan.total, 1)} aria-label="Progreso del escaneo" /></>}
              {covers && covers.albums > 0 && <><br /><small>Portadas: {covers.withCover} de {covers.albums} álbumes{covers.pending > 0 ? ` · ${covers.pending} pendientes` : ""}</small></>}
            </p>
          ) : <p>Cargando…</p>}
          <p><a href="#biblioteca" onClick={(e) => { e.preventDefault(); onNavigate("biblioteca"); }}>Abrir la discoteca</a></p>
        </section>

        <section aria-label="Estado del servidor" className="card">
          <h3>Estado del servidor</h3>
          {status ? (
            <dl>
              <dt>Tiempo en marcha</dt><dd>{uptime(status.uptimeMs)}</dd>
              <dt>Base de datos</dt><dd>{status.db}</dd>
              <dt>Clientes en vivo</dt><dd>{status.connections.public} públicos · {status.connections.admin} admin</dd>
            </dl>
          ) : <p>Cargando…</p>}
          {status && status.connections.public >= 4 && status.connections.publicIps === 1 && (
            <p role="note" className="badge warn">⚠ Todos los clientes llegan desde la misma IP: se comparte el voto. Revisa que no haya un repetidor con NAT entre el router y los móviles.</p>
          )}
          <p>Canal en vivo: <span role="status" aria-label="Canal en vivo">{connected ? "conectado" : "reconectando…"}</span></p>
        </section>
      </div>

      <section aria-label="Registro de auditoría">
        <h3>Auditoría ({audit?.total ?? 0})</h3>
        <ScrollTable label="Tabla de auditoría">
            <thead><tr><th scope="col">Hora</th><th scope="col">Actor</th><th scope="col">Acción</th><th scope="col">Detalle</th></tr></thead>
            <tbody>
              {audit?.items.map((a) => (
                <tr key={a.id}>
                  <td>{new Date(a.at).toLocaleString([], { day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit" })}</td>
                  <td>{a.actor}</td>
                  <td title={a.action}>{AUDIT_LABEL[a.action] ?? a.action}</td>
                  <td>{auditDetail(a.details) || a.target || ""}</td>
                </tr>
              ))}
            </tbody>
          </ScrollTable>
        {pages > 1 && (
          <nav className="row" aria-label="Páginas de auditoría">
            <button disabled={auditPage === 0} onClick={() => setAuditPage(auditPage - 1)}>Más recientes</button>
            <span>Página {auditPage + 1} de {pages}</span>
            <button disabled={auditPage + 1 >= pages} onClick={() => setAuditPage(auditPage + 1)}>Más antiguas</button>
          </nav>
        )}
      </section>
    </>
  );
}
