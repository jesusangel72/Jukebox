import { ScrollTable } from "./ScrollTable";
import { useCallback, useEffect, useMemo, useState } from "react";
import { api, ApiError, putFile } from "../../api/client";
import { Cover } from "../../components/Cover";
import { TagChip } from "./TagChip";
import { TagSelect } from "./TagSelect";
import { formatDuration, type MetadataBatch, type MetadataResult, type Page, type RelinkCandidates, type Scan, type Tag, type Track, type MissingCover } from "./types";

type Status = "all" | "available" | "missing" | "blocked";
type Library = { source: string; tracks: number; available: number; unavailable: number };

const PAGE_SIZE = 25;
const msg = (e: unknown) => (e instanceof ApiError ? e.message : "Error de red");

function ScanBar({ scan }: { scan: Scan }) {
  if (scan.state === "IDLE") return null;
  const pct = scan.total ? Math.round((scan.processed / scan.total) * 100) : 0;
  return (
    <div role="status" aria-label="Estado del escaneo" className="scan">
      {scan.state === "RUNNING" && <progress value={scan.processed} max={Math.max(scan.total, 1)} />}{" "}
      <strong>{{ RUNNING: `Escaneando… ${pct}%`, DONE: "Escaneo terminado", ABORTED: "Escaneo abortado (sin cambios)", FAILED: "Escaneo fallido", IDLE: "" }[scan.state]}</strong>
      {" "}— nuevas {scan.added}, actualizadas {scan.updated}, movidas {scan.moved}, desaparecidas {scan.missing}, duplicadas {scan.duplicates}, errores {scan.errors}
      {scan.message && <div className="error">{scan.message}</div>}
    </div>
  );
}

/** Progreso de la búsqueda de metadatos en lote (MusicBrainz, una pista cada segundo). */
function MetadataBar({ p }: { p: MetadataBatch | null }) {
  if (!p || p.state === "IDLE") return null;
  const pct = p.total ? Math.round((p.processed / p.total) * 100) : 0;
  return (
    <div role="status" aria-label="Estado de la búsqueda de metadatos" className="scan">
      {p.state === "RUNNING" && <progress value={p.processed} max={Math.max(p.total, 1)} />}{" "}
      <strong>{p.state === "RUNNING" ? `Buscando metadatos… ${pct}%` : "Búsqueda de metadatos terminada"}</strong>
      {" "}— etiquetadas {p.tagged}, no encontradas {p.notFound}, errores {p.errors}
    </div>
  );
}

/** Portada de la pista: por defecto la comparte con su álbum; en la ficha se puede fijar una solo para esa canción. */
function CoverEditor({ track, onCoverChanged }: { track: Track; onCoverChanged: () => void }) {
  // Versión nueva en cada apertura: el navegador reutiliza dentro de la página una imagen ya cargada con la misma URL sin preguntar al servidor,
  // y al reabrir la pista saldría la portada anterior al cambio.
  const [ver, setVer] = useState(() => Date.now());
  const [info, setInfo] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const run = async (fn: () => Promise<string | null>) => {
    setBusy(true); setError(null); setInfo(null);
    try { setInfo(await fn()); setVer(Date.now()); onCoverChanged(); } catch (e) { setError(msg(e)); } finally { setBusy(false); }
  };
  const controls = (suffix: string, scope: string) => (
    <>
      <label>Subir imagen (JPEG, PNG o WebP, hasta 2 MiB)
        <input type="file" accept="image/jpeg,image/png,image/webp" disabled={busy}
          onChange={(e) => { const f = e.target.files?.[0]; e.target.value = ""; if (f) run(async () => { await putFile(`/admin/tracks/${track.id}/cover${suffix}`, f); return `Portada guardada (${scope})`; }); }} />
      </label>
      <p>
        <button disabled={busy} onClick={() => run(async () => ((await api<{ found: boolean }>(`/admin/tracks/${track.id}/cover/fetch${suffix}`, { method: "POST", body: {} })).found ? `Portada descargada (${scope})` : "No se encontró en Internet"))}>
          Buscar en Internet
        </button>{" "}
        <button disabled={busy} onClick={() => run(async () => { await api(`/admin/tracks/${track.id}/cover${suffix}`, { method: "DELETE" }); return `Portada quitada (${scope})`; })}>Quitar</button>
      </p>
    </>
  );
  return (
    <section aria-label="Portada del álbum">
      {track.album ? (
        <>
          <h4>Portada del álbum «{track.album}» (compartida por todas sus canciones)</h4>
          <Cover track={track} ver={ver} className="admin-cover" />
          {controls("", "todo el álbum")}
          <h4>Solo esta pista (anula la del álbum)</h4>
          {controls("?trackOnly=1", "solo esta pista")}
        </>
      ) : (
        <>
          <h4>Portada de la pista</h4>
          <Cover track={track} ver={ver} className="admin-cover" />
          {controls("", "solo esta pista")}
        </>
      )}
      {info && <p role="status">{info}</p>}
      {error && <p role="alert" className="error">{error}</p>}
    </section>
  );
}

function EditPanel({ track, tags, onCoverChanged, onClose, onChanged }: { track: Track; tags: Tag[]; onCoverChanged: () => void; onClose: () => void; onChanged: () => void }) {
  const [title, setTitle] = useState(track.title);
  const [renameFile, setRenameFile] = useState(false);
  const [year, setYear] = useState(track.releaseYearManual?.toString() ?? "");
  const [blocked, setBlocked] = useState(track.blocked);
  const [reason, setReason] = useState(track.blockReason ?? "");
  const [add, setAdd] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [meta, setMeta] = useState<string | null>(null);
  const [metaBusy, setMetaBusy] = useState(false);
  const titleChanged = title.trim() !== track.title;

  const run = async (fn: () => Promise<unknown>) => {
    setError(null);
    try {
      await fn();
      onChanged();
    } catch (e) {
      setError(msg(e));
    }
  };

  const lookupMetadata = async () => {
    setError(null); setMeta(null); setMetaBusy(true);
    try {
      const r = await api<MetadataResult>(`/admin/tracks/${track.id}/metadata`, { method: "POST", body: {} });
      setMeta(!r.found
        ? "MusicBrainz no encontró la canción"
        : `MusicBrainz: año ${r.year ?? "desconocido"} · géneros: ${r.genres.join(", ") || "sin géneros"} — etiquetas añadidas: ${r.tagsAdded.join(", ") || "ninguna"}`);
      onChanged();
    } catch (e) { setError(msg(e)); } finally { setMetaBusy(false); }
  };

  return (
    <aside className="panel" aria-label={`Editar ${track.title}`}>
      <h3>{track.title}</h3>
      <p>{track.artist || "Artista desconocido"} · {track.album || "Sin álbum"}</p>
      <label>Título
        <input value={title} maxLength={200} onChange={(e) => setTitle(e.target.value)} />
      </label>
      {titleChanged && (
        <label className="inline">
          <input type="checkbox" checked={renameFile} onChange={(e) => setRenameFile(e.target.checked)} /> Renombrar también el archivo en la carpeta de música
        </label>
      )}
      {titleChanged && renameFile && <small>El archivo pasa a llevar el título nuevo (conservando el resto del nombre y la extensión). Si tiene etiquetas internas con el título antiguo, el próximo escaneo restaurará ese título.</small>}
      <label>Año manual (el del archivo es {track.year && !track.releaseYearManual ? track.year : "desconocido"})
        <input type="number" min={1900} max={2100} value={year} onChange={(e) => setYear(e.target.value)} />
      </label>
      <label className="inline"><input type="checkbox" checked={blocked} onChange={(e) => setBlocked(e.target.checked)} /> Bloqueada (no se podrá votar ni reproducir)</label>
      {blocked && <label>Motivo<input value={reason} onChange={(e) => setReason(e.target.value)} maxLength={200} /></label>}
      <p>
        <button onClick={() => run(() => api(`/admin/tracks/${track.id}`, { method: "PATCH", body: { releaseYearManual: year ? Number(year) : null, clearReleaseYear: !year, blocked, blockReason: blocked ? reason : null, title: titleChanged ? title.trim() : null, renameFile: titleChanged && renameFile } }))}>
          Guardar
        </button>{" "}
        <button onClick={onClose}>Cerrar</button>
      </p>
      <CoverEditor track={track} onCoverChanged={onCoverChanged} />
      <h4>Metadatos en Internet</h4>
      <p>
        <button disabled={metaBusy} onClick={lookupMetadata}>Buscar en MusicBrainz</button>{" "}
        <small>Busca la canción por artista y título y añade la década y el género que falten (no quita etiquetas).</small>
      </p>
      {meta && <p role="status">{meta}</p>}
      <h4>Etiquetas</h4>
      <p>
        {track.tags.length === 0 && "Sin etiquetas "}
        {track.tags.map((t) => (
          <span key={t.id} className="chip-wrap">
            <TagChip tag={t} />
            <button className="link" aria-label={`Quitar ${t.name}`} onClick={() => run(() => api("/admin/tracks/batch/tags", { method: "POST", body: { trackIds: [track.id], remove: [t.id] } }))}>×</button>
          </span>
        ))}
      </p>
      <TagSelect tags={tags.filter((t) => !track.tags.some((x) => x.id === t.id))} value={add} onChange={setAdd} label="Añadir etiqueta" />{" "}
      {add && <button onClick={() => run(async () => { await api("/admin/tracks/batch/tags", { method: "POST", body: { trackIds: [track.id], add: [Number(add)] } }); setAdd(""); })}>Añadir</button>}
      {error && <p role="alert" className="error">{error}</p>}
    </aside>
  );
}

type CoverStatus = { albums: number; withCover: number; notFound: number; pending: number; running: boolean; onlineEnabled: boolean };

/** Resumen de portadas (del álbum, puestas a mano o buscadas en Internet). El estado lo sondea la página. */
function CoversBar({ c }: { c: CoverStatus | null }) {
  if (!c || c.albums === 0) return null;
  return (
    <p className="row" aria-label="Portadas">
      <span>
        Portadas: <strong>{c.withCover}</strong> de {c.albums} álbumes
        {c.notFound > 0 && <> · {c.notFound} sin encontrar</>}
        {c.pending > 0 && <> · {c.pending} pendientes</>}
        {c.running && " (buscando…)"}
        {!c.onlineEnabled && <><br /><small>La búsqueda en Internet está desactivada (Configuración).</small></>}
      </span>
    </p>
  );
}

function Missing({ onChanged }: { onChanged: () => void }) {
  const [items, setItems] = useState<RelinkCandidates[]>([]);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(() => { api<RelinkCandidates[]>("/admin/library/missing").then(setItems, (e) => setError(msg(e))); }, []);
  useEffect(load, [load]);
  const removeFromDatabase = async (t: RelinkCandidates["track"]) => {
    if (!confirm(`¿Borrar «${t.title}» de la base de datos? Se perderán sus etiquetas, votos e historial. El archivo ya no está en la carpeta de música.`)) return;
    setError(null);
    try { await api("/admin/tracks/batch/delete-from-database", { method: "POST", body: { trackIds: [t.id] } }); load(); onChanged(); } catch (e) { setError(msg(e)); }
  };
  return (
    <section aria-label="Pistas desaparecidas">
      <p>Archivos que ya no están en la carpeta. Conservan sus etiquetas e historial; si reaparecen en cualquier ubicación se recuperan solos. Si se volvió a codificar el archivo, repara la referencia con el candidato.</p>
      {error && <p role="alert" className="error">{error}</p>}
      {items.length === 0 ? <p>No hay pistas desaparecidas.</p> : (
        <ScrollTable label="Pistas">
          <thead><tr><th>Pista</th><th>Etiquetas</th><th>Candidatos</th><th></th></tr></thead>
          <tbody>
            {items.map(({ track, candidates }) => (
              <tr key={track.id}>
                <td>{track.title}<br /><small>{track.artist}</small></td>
                <td>{track.tags.map((t) => <TagChip key={t.id} tag={t} />)}</td>
                <td>
                  {candidates.length === 0 && <small>Ninguno</small>}
                  {candidates.map((c) => (
                    <div key={c.id}>
                      {c.title} · {c.artist} · {formatDuration(c.durationMs)}{" "}
                      <button onClick={async () => {
                        try { await api(`/admin/tracks/${track.id}/relink`, { method: "POST", body: { toTrackId: c.id } }); load(); onChanged(); } catch (e) { setError(msg(e)); }
                      }}>Reparar con este</button>
                    </div>
                  ))}
                </td>
                <td><button aria-label={`Borrar ${track.title} de la base de datos`} onClick={() => removeFromDatabase(track)}>Borrar de la base de datos…</button></td>
              </tr>
            ))}
          </tbody>
        </ScrollTable>
      )}
    </section>
  );
}

/** Álbumes y canciones sueltas sin portada; «Corregir» abre una pista del álbum para subir una imagen o buscarla. */
function NoCovers({ covers, onEdit, onRefresh }: { covers: CoverStatus | null; onEdit: (id: number) => void; onRefresh: () => void }) {
  const [items, setItems] = useState<MissingCover[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(() => { api<MissingCover[]>("/admin/covers/missing").then(setItems, (e) => setError(msg(e))); }, []);
  // Se recarga cuando el sondeo de estado ve un cambio (p. ej. una portada arreglada): el álbum desaparece de la lista solo.
  const fijadas = covers ? `${covers.albums}/${covers.withCover}` : "";
  useEffect(() => { if (fijadas) load(); }, [fijadas, load]);
  const pendientes = covers ? covers.pending + covers.notFound : 0;
  return (
    <section aria-label="Álbumes sin portada">
      <p>Álbumes y canciones sueltas sin portada. «Corregir» abre una pista del álbum para subir una imagen o buscarla en Internet.</p>
      {pendientes > 0 && (
        <p className="row">
          <button disabled={!covers || covers.running} onClick={() => api("/admin/covers/refresh", { method: "POST", body: {} }).then(onRefresh, () => {})}>Actualizar Sin portada</button>
          {covers?.running && " (buscando…)"}
        </p>
      )}
      {error && <p role="alert" className="error">{error}</p>}
      {items?.length === 0 && <p>Todas las portadas están puestas.</p>}
      {items && items.length > 0 && (
        <ScrollTable label="Álbumes sin portada">
          <thead><tr><th>Álbum</th><th>Estado</th><th></th></tr></thead>
          <tbody>
            {items.map((c) => (
              <tr key={c.trackId}>
                <td>{c.album || c.title}{!c.album && <span className="badge">Suelta</span>}<br /><small>{c.artist || "—"}</small></td>
                <td>{c.pending ? "Pendiente de buscar" : "Sin encontrar"}</td>
                <td><button onClick={() => onEdit(c.trackId)}>Corregir</button></td>
              </tr>
            ))}
          </tbody>
        </ScrollTable>
      )}
    </section>
  );
}

export function LibraryPage() {
  const [view, setView] = useState<"tracks" | "missing" | "nocover">("tracks");
  const [lib, setLib] = useState<Library | null>(null);
  const [scan, setScan] = useState<Scan>({ state: "IDLE", total: 0, processed: 0, added: 0, updated: 0, moved: 0, missing: 0, duplicates: 0, errors: 0 });
  const [tags, setTags] = useState<Tag[]>([]);
  const [q, setQ] = useState("");
  const [debouncedQ, setDebouncedQ] = useState("");
  const [filterTags, setFilterTags] = useState<number[]>([]);
  const [status, setStatus] = useState<Status>("all");
  const [page, setPage] = useState(0);
  const [data, setData] = useState<Page<Track> | null>(null);
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [allMatching, setAllMatching] = useState(false);
  const [batchTag, setBatchTag] = useState("");
  const [filterPick, setFilterPick] = useState("");
  const [editing, setEditing] = useState<Track | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [covers, setCovers] = useState<CoverStatus | null>(null);
  const [metaBatch, setMetaBatch] = useState<MetadataBatch | null>(null);
  const [coverVer, setCoverVer] = useState(() => Date.now()); // cambia al tocar una portada: la tabla vuelve a pedir las imágenes

  useEffect(() => { const t = setTimeout(() => { setDebouncedQ(q); setPage(0); }, 300); return () => clearTimeout(t); }, [q]);

  const params = useMemo(() => {
    const p = new URLSearchParams();
    if (debouncedQ) p.set("q", debouncedQ);
    filterTags.forEach((t) => p.append("tag", String(t)));
    if (status === "available") p.set("available", "true");
    if (status === "missing") p.set("available", "false");
    if (status === "blocked") p.set("blocked", "true");
    return p;
  }, [debouncedQ, filterTags, status]);

  const loadMeta = useCallback(() => {
    api<Library>("/admin/library").then(setLib, () => {});
    api<Tag[]>("/admin/tags").then(setTags, () => {});
  }, []);
  const loadCovers = useCallback(() => { api<CoverStatus>("/admin/covers").then(setCovers, () => {}); }, []);
  useEffect(() => { loadCovers(); const t = setInterval(loadCovers, 5000); return () => clearInterval(t); }, [loadCovers]);
  const loadTracks = useCallback(() => {
    const p = new URLSearchParams(params);
    p.set("page", String(page));
    p.set("pageSize", String(PAGE_SIZE));
    api<Page<Track>>(`/admin/tracks?${p}`).then(setData, (e) => setError(msg(e)));
  }, [params, page]);
  const reloadAll = useCallback(() => { loadMeta(); loadTracks(); loadCovers(); }, [loadMeta, loadTracks, loadCovers]);

  useEffect(loadMeta, [loadMeta]);
  useEffect(loadTracks, [loadTracks]);
  useEffect(() => { setSelected(new Set()); setAllMatching(false); }, [params, page]);
  useEffect(() => { api<Scan>("/admin/library/scan").then(setScan, () => {}); }, []);

  // Mientras hay un escaneo en curso se consulta su progreso; al terminar se recarga todo.
  useEffect(() => {
    if (scan.state !== "RUNNING") return;
    const t = setInterval(async () => {
      const s = await api<Scan>("/admin/library/scan").catch(() => null);
      if (s) { setScan(s); if (s.state !== "RUNNING") reloadAll(); }
    }, 700);
    return () => clearInterval(t);
  }, [scan.state, reloadAll]);

  // Búsqueda de metadatos en lote: se sigue su progreso hasta que termina (puede venir ya en marcha de otra pestaña).
  useEffect(() => { api<MetadataBatch>("/admin/tracks/batch/metadata").then(setMetaBatch, () => {}); }, []);
  useEffect(() => {
    if (metaBatch?.state !== "RUNNING") return;
    const t = setInterval(async () => {
      const s = await api<MetadataBatch>("/admin/tracks/batch/metadata").catch(() => null);
      if (s) { setMetaBatch(s); if (s.state !== "RUNNING") { setNotice(`Metadatos: ${s.tagged} pistas etiquetadas, ${s.notFound} no encontradas, ${s.errors} errores`); reloadAll(); } }
    }, 1000);
    return () => clearInterval(t);
  }, [metaBatch?.state, reloadAll]);

  const startScan = async () => {
    setError(null);
    try { setScan(await api<Scan>("/admin/library/scan", { method: "POST", body: {} })); } catch (e) { setError(msg(e)); }
  };

  const startMetadata = async () => {
    setError(null); setNotice(null);
    const selection = allMatching
      ? { filter: { q: debouncedQ, tagIds: filterTags, available: status === "available" ? true : status === "missing" ? false : null, blocked: status === "blocked" ? true : null } }
      : { trackIds: [...selected] };
    try {
      const p = await api<MetadataBatch>("/admin/tracks/batch/metadata", { method: "POST", body: selection });
      setMetaBatch(p);
      setNotice(`Buscando metadatos de ${p.total} pistas… (una por segundo)`);
    } catch (e) { setError(msg(e)); }
  };

  const toggle = (id: number) => setSelected((s) => { const n = new Set(s); n.has(id) ? n.delete(id) : n.add(id); return n; });
  const pageIds = data?.items.map((t) => t.id) ?? [];
  const allOnPage = pageIds.length > 0 && pageIds.every((id) => selected.has(id));
  const count = allMatching ? data?.total ?? 0 : selected.size;

  const batch = async (kind: "add" | "remove") => {
    setError(null); setNotice(null);
    const selection = allMatching
      ? { filter: { q: debouncedQ, tagIds: filterTags, available: status === "available" ? true : status === "missing" ? false : null, blocked: status === "blocked" ? true : null } }
      : { trackIds: [...selected] };
    try {
      const r = await api<{ affected: number }>("/admin/tracks/batch/tags", { method: "POST", body: { ...selection, [kind]: [Number(batchTag)] } });
      setNotice(`${kind === "add" ? "Etiqueta añadida" : "Etiqueta retirada"} en ${r.affected} pistas`);
      reloadAll();
    } catch (e) { setError(msg(e)); }
  };

  // Borrado destructivo: pide confirmación y elimina los archivos del teléfono. Opcionalmente (segunda confirmación)
  // también borra las pistas de la base de datos, perdiendo etiquetas, votos e historial.
  const deleteTracks = async (ids: number[]) => {
    const n = ids.length;
    if (n === 0) return;
    if (!confirm(`¿Borrar los archivos de ${n} pista${n === 1 ? "" : "s"} de la memoria del teléfono? No se puede deshacer.`)) return;
    const alsoDb = confirm(`¿Borrarlas también de la base de datos? Se perderán sus etiquetas, votos e historial; si solo borras los archivos quedarán como «desaparecidas» y se recuperarían solas si vuelven.`);
    setError(null); setNotice(null);
    try {
      const r = await api<{ deleted: number; absent: number; failed: number; dbDeleted?: number; playing?: number }>("/admin/tracks/batch/delete-files", { method: "POST", body: { trackIds: ids, alsoDeleteFromDatabase: alsoDb } });
      setNotice(`Archivos borrados: ${r.deleted}${r.absent ? ` · ya no estaban: ${r.absent}` : ""}${r.failed ? ` · sin poder borrar: ${r.failed}` : ""}${r.dbDeleted ? ` · borradas de la base de datos: ${r.dbDeleted}` : ""}${r.playing ? ` · sonando/reservadas (no tocadas): ${r.playing}` : ""}`);
      setSelected(new Set()); setAllMatching(false);
      reloadAll();
    } catch (e) { setError(msg(e)); }
  };

  // Abrir el editor de una pista que no está en la página actual (p. ej. desde «Sin portada»).
  const openEditor = async (id: number) => {
    setError(null);
    try { setEditing(await api<Track>(`/admin/tracks/${id}`)); } catch (e) { setError(msg(e)); }
  };
  const onCoverChanged = useCallback(() => { setCoverVer(Date.now()); loadCovers(); }, [loadCovers]);

  return (
    <>
      <h2>Discoteca</h2>
      <div className="row">
        <span>
          {lib ? <><strong>{lib.available}</strong> disponibles · <strong>{lib.unavailable}</strong> desaparecidas · {lib.tracks} en total</> : "…"}
          <br /><small>Carpeta: {lib?.source || "sin configurar (se elige en el teléfono anfitrión)"}</small>
        </span>
        <button onClick={startScan} disabled={!lib?.source || scan.state === "RUNNING"}>Escanear discoteca</button>
      </div>
      <ScanBar scan={scan} />
      <MetadataBar p={metaBatch} />
      <CoversBar c={covers} />
      {error && <p role="alert" className="error">{error}</p>}
      {notice && <p role="status" aria-label="Aviso">{notice}</p>}

      <nav className="tabs sub" aria-label="Vista de discoteca">
        <button aria-pressed={view === "tracks"} onClick={() => setView("tracks")}>Pistas</button>
        <button aria-pressed={view === "nocover"} onClick={() => setView("nocover")}>Sin portada ({covers ? covers.pending + covers.notFound : 0})</button>
        <button aria-pressed={view === "missing"} onClick={() => setView("missing")}>Desaparecidas ({lib?.unavailable ?? 0})</button>
      </nav>

      {view === "missing" ? <Missing onChanged={reloadAll} /> : view === "nocover" ? (
        <NoCovers covers={covers} onEdit={openEditor} onRefresh={loadCovers} />
      ) : (
        <>
          <div className="row" role="search">
            <label>Buscar<input type="search" value={q} placeholder="título, artista o álbum" onChange={(e) => setQ(e.target.value)} /></label>
            <label>Estado
              <select value={status} onChange={(e) => { setStatus(e.target.value as Status); setPage(0); }}>
                <option value="all">Todas</option><option value="available">Disponibles</option>
                <option value="missing">Desaparecidas</option><option value="blocked">Bloqueadas</option>
              </select>
            </label>
            <TagSelect tags={tags.filter((t) => !filterTags.includes(t.id))} value={filterPick} label="Filtrar por etiqueta" hideEmpty
              onChange={(v) => { if (v) { setFilterTags([...filterTags, Number(v)]); setPage(0); } setFilterPick(""); }} />
          </div>
          {filterTags.length > 0 && (
            <p aria-label="Filtros activos">
              {filterTags.map((id) => {
                const t = tags.find((x) => x.id === id);
                return t && <span key={id} className="chip-wrap"><TagChip tag={t} /><button className="link" aria-label={`Quitar filtro ${t.name}`} onClick={() => { setFilterTags(filterTags.filter((x) => x !== id)); setPage(0); }}>×</button></span>;
              })}
              <small> (misma categoría: cualquiera · categorías distintas: todas)</small>
            </p>
          )}

          {count > 0 && (
            <div className="batch" role="region" aria-label="Acciones en lote">
              <strong>{count} seleccionadas</strong>
              {!allMatching && allOnPage && (data?.total ?? 0) > pageIds.length && (
                <button className="link" onClick={() => setAllMatching(true)}>Seleccionar las {data!.total} pistas que cumplen el filtro</button>
              )}
              <TagSelect tags={tags} value={batchTag} onChange={setBatchTag} label="Etiqueta" />
              <button disabled={!batchTag} onClick={() => batch("add")}>Añadir etiqueta</button>
              <button disabled={!batchTag} onClick={() => batch("remove")}>Quitar etiqueta</button>
              <button disabled={metaBatch?.state === "RUNNING"} title={count > 500 ? "Máximo 500 pistas por búsqueda" : "Busca género y década en MusicBrainz, una pista por segundo"} onClick={startMetadata}>Buscar metadatos…</button>
              <button disabled={allMatching} title={allMatching ? "Desactiva «seleccionar todas las que cumplen el filtro» para poder borrar archivos" : undefined} onClick={() => deleteTracks([...selected])}>Borrar archivos…</button>
            </div>
          )}

          <ScrollTable label="Pistas desaparecidas">
            <thead>
              <tr>
                <th><input type="checkbox" aria-label="Seleccionar la página" checked={allOnPage} onChange={() => { setAllMatching(false); setSelected(allOnPage ? new Set() : new Set(pageIds)); }} /></th>
                <th>Portada</th><th>Título</th><th>Artista</th><th>Año</th><th>Duración</th><th>Etiquetas</th><th></th>
              </tr>
            </thead>
            <tbody>
              {data?.items.map((t) => (
                <tr key={t.id} className={t.available ? "" : "dim"}>
                  <td><input type="checkbox" aria-label={`Seleccionar ${t.title}`} checked={allMatching || selected.has(t.id)} disabled={allMatching} onChange={() => toggle(t.id)} /></td>
                  <td><Cover track={t} ver={coverVer} className="admin-cover-sm" /></td>
                  <td>{t.title}{!t.available && <span className="badge warn">Desaparecida</span>}{t.blocked && <span className="badge">Bloqueada</span>}<br /><small>{t.album}</small></td>
                  <td>{t.artist || "—"}</td>
                  <td>{t.year ?? "—"}</td>
                  <td>{formatDuration(t.durationMs)}</td>
                  <td>{t.tags.map((x) => <TagChip key={x.id} tag={x} />)}</td>
                  <td>
                    <button onClick={() => setEditing(t)}>Editar</button>{" "}
                    <button aria-label={`Borrar ${t.title}`} onClick={() => deleteTracks([t.id])}>Borrar…</button>
                  </td>
                </tr>
              ))}
              {data && data.items.length === 0 && <tr><td colSpan={8}>No hay pistas con ese filtro.</td></tr>}
            </tbody>
          </ScrollTable>
          {data && (
            <p className="row">
              <button disabled={page === 0} onClick={() => setPage(page - 1)}>Anterior</button>
              <span>Página {page + 1} de {Math.max(1, Math.ceil(data.total / PAGE_SIZE))} · {data.total} pistas</span>
              <button disabled={(page + 1) * PAGE_SIZE >= data.total} onClick={() => setPage(page + 1)}>Siguiente</button>
            </p>
          )}
        </>
      )}

      {editing && <EditPanel track={data?.items.find((t) => t.id === editing.id) ?? editing} tags={tags} onCoverChanged={onCoverChanged} onClose={() => setEditing(null)} onChanged={reloadAll} />}
    </>
  );
}
