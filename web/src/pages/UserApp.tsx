import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "../api/client";
import type { PlaybackAt, QItem, QueueState, Track } from "../api/types";
import { Cover } from "../components/Cover";
import { useHealth } from "../hooks/useHealth";
import { useLive, useTick } from "../hooks/useLive";
import { mmss, progressOf, statusLabel, votos } from "../lib/playback";
import "./public.css";

// Interfaz pública. Toda la lógica de negocio (quién puede votar, qué es votable, en qué orden suena) vive en el servidor:
// aquí solo se pinta lo que el servidor dice y se cuenta hacia atrás el tiempo que él calculó.

type CatalogItem = Track & { voteState: string; score?: number; myVotes?: number };
type CatalogPage = { items: CatalogItem[]; page: number; pageSize: number; total: number };
type Tag = { id: number; name: string; category: string; trackCount: number };
type VoteResult = { position?: number };

const PAGE_SIZE = 12;

const STATE_LABEL: Record<string, string> = {
  CURRENT: "Sonando ahora",
  NEXT: "La siguiente",
  MY_VOTE: "Tu voto",
  QUEUED: "En cola",
  RECENTLY_PLAYED: "Sonó hace poco",
  ARTIST_COOLDOWN: "Artista reciente",
  QUEUE_FULL: "Cola llena",
};
const KIND_LABEL: Record<string, string> = { ADMIN: "Elegida por el local", AUTOFILL: "Aleatoria" };
const CATEGORY_LABEL: Record<string, string> = {
  GENRE: "Género",
  DECADE: "Década",
  MOOD: "Ambiente",
  ENERGY: "Energía",
  DANCEABILITY: "Bailable",
  LANGUAGE: "Idioma",
  OCCASION: "Ocasión",
  CUSTOM: "Otras",
};

function QueueRow({ item, showScores }: { item: QItem; showScores: boolean }) {
  return (
    <li>
      <strong>{item.track.title}</strong>
      <small> · {item.track.artist}</small>
      {showScores && item.score != null && <span className="badge"> {votos(item.score)}</span>}
      {KIND_LABEL[item.kind] && <span className="badge">{KIND_LABEL[item.kind]}</span>}
      {item.delayed && <span className="badge warn">Espera su turno</span>}
    </li>
  );
}

function NowPlaying({ queue, playback, coverVer }: { queue: QueueState | null; playback: PlaybackAt | null; coverVer: number }) {
  const { current, duration, position } = progressOf(queue, playback);
  const status = playback?.status;
  return (
    <section aria-label="Sonando ahora" className="card now">
      <h2>Sonando ahora</h2>
      {current ? (
        <>
          <Cover track={current} ver={coverVer} className="now-cover" />
          <p className="title">{current.title}</p>
          <p className="artist">{current.artist}{current.year ? ` · ${current.year}` : ""}</p>
          {duration > 0 && (
            <p className="progress">
              <progress max={duration} value={position} aria-label="Progreso de la canción" />
              <span aria-hidden="true">{mmss(position)} / {mmss(duration)}</span>
            </p>
          )}
          {status && status !== "PLAYING" && <p className="badge warn">{statusLabel(status, !!(queue?.next || queue?.pending.length))}</p>}
        </>
      ) : (
        <p>{status === "STOPPED" ? "Nada sonando. El reproductor está detenido." : "Nada sonando todavía. ¡Vota una canción!"}</p>
      )}
      {queue?.next && <p className="next">A continuación: <strong>{queue.next.track.title}</strong> <small>· {queue.next.track.artist}</small></p>}
    </section>
  );
}

function Filters({ tags, selected, onToggle, onClear }: { tags: Tag[]; selected: number[]; onToggle: (id: number) => void; onClear: () => void }) {
  if (tags.length === 0) return null;
  const categories = [...new Set(tags.map((t) => t.category))];
  return (
    <details className="filters" open={selected.length > 0 || undefined}>
      <summary>Filtros{selected.length > 0 ? ` (${selected.length})` : ""}</summary>
      {categories.map((c) => (
        <fieldset key={c}>
          <legend>{CATEGORY_LABEL[c] ?? c}</legend>
          {tags.filter((t) => t.category === c).map((t) => (
            <button key={t.id} type="button" className="chip" aria-pressed={selected.includes(t.id)} onClick={() => onToggle(t.id)}>
              {t.name} <small>{t.trackCount}</small>
            </button>
          ))}
        </fieldset>
      ))}
      {selected.length > 0 && <button type="button" className="link" onClick={onClear}>Quitar filtros</button>}
    </details>
  );
}

export function UserApp() {
  const { health, error } = useHealth();
  const [catalog, setCatalog] = useState<CatalogPage | null>(null);
  const [tags, setTags] = useState<Tag[]>([]);
  const [selected, setSelected] = useState<number[]>([]);
  const [q, setQ] = useState("");
  const [debouncedQ, setDebouncedQ] = useState("");
  const [page, setPage] = useState(0);
  const [message, setMessage] = useState<{ kind: "ok" | "error"; text: string } | null>(null);
  const [busy, setBusy] = useState(false);
  useTick(1000);

  useEffect(() => { const t = setTimeout(() => { setDebouncedQ(q); setPage(0); }, 300); return () => clearTimeout(t); }, [q]);

  const loadTags = useCallback(() => {
    api<Tag[]>("/tags").then(
      (t) => { setTags(t); setSelected((s) => s.filter((id) => t.some((x) => x.id === id))); },
      (e) => { if (e instanceof ApiError && e.code === "SESSION_INACTIVE") { setTags([]); setSelected([]); } },
    );
  }, []);
  const catalogSeq = useRef(0); // una respuesta antigua (otra página, otra búsqueda) no pisa a la última petición
  const loadCatalog = useCallback(() => {
    const id = ++catalogSeq.current;
    const p = new URLSearchParams({ page: String(page), pageSize: String(PAGE_SIZE) });
    if (debouncedQ) p.set("q", debouncedQ);
    selected.forEach((id) => p.append("tag", String(id)));
    api<CatalogPage>(`/sessions/current/tracks?${p}`).then((c) => { if (id === catalogSeq.current) setCatalog(c); }, (e) => {
      if (id === catalogSeq.current && e instanceof ApiError && e.code === "SESSION_INACTIVE") setCatalog(null);
    });
  }, [page, debouncedQ, selected]);

  const { session, sessionAt, queue, playback, connected, coverVer, loadSession, loadQueue } = useLive({
    onResync: () => { loadTags(); loadCatalog(); },
    onEvent: (e) => {
      if (e.type === "queue.updated" || e.type === "votes.updated") loadCatalog();
      else if (e.type === "catalog.updated" || e.type === "session.updated" || e.type === "settings.updated") { loadTags(); loadCatalog(); }
    },
  });

  useEffect(loadTags, [loadTags]);
  useEffect(loadCatalog, [loadCatalog]);
  useEffect(() => { setPage(0); }, [selected]);

  // El servidor manda el tiempo restante; el móvil solo lo cuenta hacia atrás con su reloj monótono.
  const remaining = session ? Math.max(0, sessionAt.current + session.client.cooldown.remainingMs - performance.now()) : 0;
  const wasWaiting = useRef(false);
  useEffect(() => {
    if (remaining > 0) wasWaiting.current = true;
    else if (wasWaiting.current) { wasWaiting.current = false; setMessage({ kind: "ok", text: "Ya puedes votar de nuevo." }); }
  }, [remaining]);

  const vote = async (trackId: number) => {
    setBusy(true);
    setMessage(null);
    try {
      // randomUUID solo existe en contextos seguros y la web se sirve por http en la red local; getRandomValues sí funciona.
      const key = Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");
      const call = () => api<VoteResult>("/votes", { method: "POST", body: { trackId }, headers: { "Idempotency-Key": key } });
      // Un fallo de red se reintenta una vez con la misma clave: el servidor no votará dos veces.
      const r = await call().catch((e) => { if (e instanceof ApiError) throw e; return call(); });
      const where = r?.position == null ? "" : r.position === 0 ? " Es la siguiente en sonar." : ` Va la nº ${r.position + 1} de la cola.`;
      setMessage({ kind: "ok", text: `¡Voto registrado!${where}` });
    } catch (e) {
      setMessage({ kind: "error", text: e instanceof ApiError ? e.message : "No se pudo votar: sin conexión" });
    } finally {
      setBusy(false);
      loadSession(); loadQueue(); loadCatalog();
    }
  };

  const toggleTag = (id: number) => setSelected((s) => (s.includes(id) ? s.filter((x) => x !== id) : [...s, id]));
  const showScores = session?.ui.showScores ?? true;
  const party = session?.musicSession;
  const pages = catalog ? Math.max(1, Math.ceil(catalog.total / PAGE_SIZE)) : 1;

  return (
    <div className="jb">
      <a className="skip" href="#canciones">Ir a las canciones</a>
      <header>
        <h1>Jukebox</h1>
        <section aria-label="Fiesta actual" className="party">
          {party
            ? <p><strong>{party.themeName}</strong>{party.description ? ` · ${party.description}` : ""}</p>
            : <p>{session ? "Ahora mismo no hay ninguna fiesta activa." : "Cargando…"}</p>}
        </section>
        {!connected && <p className="offline" role="status">Sin conexión en tiempo real: se actualiza cada 10 s.</p>}
      </header>

      <main>
        {party && (
          <>
            <div className="side">
              <NowPlaying queue={queue} playback={playback} coverVer={coverVer} />

              <section aria-label="Tu voto" className="card">
                <h2>Tu voto</h2>
                <p>{remaining > 0 ? `Podrás votar de nuevo en ${mmss(remaining)}.` : "Puedes votar ya."}</p>
                <div role="status" className="ok">{message?.kind === "ok" ? message.text : ""}</div>
                <div role="alert" className="error">{message?.kind === "error" ? message.text : ""}</div>
              </section>

              <section aria-label="Cola" className="card">
                <h2>Cola</h2>
                {queue && queue.pending.length > 0
                  ? <ol>{queue.pending.map((it) => <QueueRow key={it.track.id + "-" + it.position} item={it} showScores={showScores} />)}</ol>
                  : <p>La cola está vacía.</p>}
                {queue && queue.pendingTotal > queue.pending.length && <p><small>… y {queue.pendingTotal - queue.pending.length} más.</small></p>}
              </section>
            </div>

            <section aria-label="Canciones" id="canciones" className="catalog">
              <h2>Canciones</h2>
              <label>Buscar<input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder="título, artista o álbum" /></label>
              <Filters tags={tags} selected={selected} onToggle={toggleTag} onClear={() => setSelected([])} />
              <p aria-live="polite" className="count">
                {catalog ? `${catalog.total} ${catalog.total === 1 ? "canción" : "canciones"}` : ""}
              </p>
              <ul className="songs">
                {catalog?.items.map((t) => {
                  // MY_VOTE es informativo: se puede votar otra vez la misma y los votos se acumulan.
                  const canVote = (t.voteState === "VOTABLE" || t.voteState === "QUEUED" || t.voteState === "MY_VOTE") && !busy;
                  return (
                    <li key={t.id} className={(t.myVotes ?? 0) > 0 ? "voted" : undefined}>
                      <Cover track={t} ver={coverVer} className="thumb" />
                      <span className="text">
                        <strong>{t.title}</strong><br /><small>{t.artist}{t.year ? ` · ${t.year}` : ""}</small>
                        <span className="tags">
                          {showScores && t.score != null && t.score > 0 && <span className="badge">{votos(t.score)}</span>}
                          {t.voteState === "MY_VOTE" && (t.myVotes ?? 0) > 1
                            ? <span className="badge">Tus {t.myVotes} votos</span>
                            : STATE_LABEL[t.voteState] && <span className="badge">{STATE_LABEL[t.voteState]}</span>}
                        </span>
                      </span>
                      <button onClick={() => vote(t.id)} disabled={!canVote || remaining > 0} aria-label={`Votar ${t.title}`}>{(t.myVotes ?? 0) > 0 ? "Votar +1" : "Votar"}</button>
                    </li>
                  );
                })}
                {catalog && catalog.items.length === 0 && <li>No hay canciones con esa búsqueda.</li>}
              </ul>
              {catalog && pages > 1 && (
                <nav className="pager" aria-label="Páginas de canciones">
                  <button disabled={page === 0} onClick={() => setPage(page - 1)}>Anterior</button>
                  <span>Página {page + 1} de {pages}</span>
                  <button disabled={(page + 1) * PAGE_SIZE >= catalog.total} onClick={() => setPage(page + 1)}>Siguiente</button>
                </nav>
              )}
            </section>
          </>
        )}
      </main>

      {party && remaining > 0 && <div className="cooldown" aria-hidden="true">Próximo voto en <strong>{mmss(remaining)}</strong></div>}

      <footer>
        <small>{error ? `Servidor no disponible (${error})` : health ? `Servidor: ${health.status}, base de datos: ${health.db}` : "Conectando…"}</small>
        <small> · Tiempo real: {connected ? "conectado" : "reconectando…"}</small>
      </footer>
    </div>
  );
}
