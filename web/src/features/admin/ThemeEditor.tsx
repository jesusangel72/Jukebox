import { ScrollTable } from "./ScrollTable";
import { useCallback, useEffect, useState } from "react";
import { api, ApiError } from "../../api/client";
import { TagChip } from "./TagChip";
import { TagSelect } from "./TagSelect";
import { DISCARD_LABEL, formatDuration, type Page, type Preview, type Rule, type Tag, type ThemeDetail, type Track } from "./types";

const PAGE_SIZE = 15;
const msg = (e: unknown) => (e instanceof ApiError ? e.message : "Error de red");
const plain = (r: Rule) => ({ mode: r.mode, type: r.type, tagId: r.tagId, yearFrom: r.yearFrom, yearTo: r.yearTo });

function RulesEditor({ detail, tags, onSaved, fail }: { detail: ThemeDetail; tags: Tag[]; onSaved: () => void; fail: (m: string) => void }) {
  const [rules, setRules] = useState<Rule[]>(detail.rules);
  const [mode, setMode] = useState(detail.matchMode);
  const dirty = JSON.stringify(rules.map(plain)) !== JSON.stringify(detail.rules.map(plain)) || mode !== detail.matchMode;
  const set = (i: number, patch: Partial<Rule>) => setRules(rules.map((r, j) => (j === i ? { ...r, ...patch, invalid: false } : r)));

  const save = async () => {
    try {
      await api(`/admin/themes/${detail.id}/rules`, { method: "PUT", body: { rules: rules.map(plain) } });
      if (mode !== detail.matchMode) await api(`/admin/themes/${detail.id}`, { method: "PUT", body: { name: detail.name, description: detail.description, matchMode: mode } });
      onSaved();
    } catch (e) { fail(msg(e)); }
  };

  return (
    <section aria-label="Reglas automáticas">
      <h3>Reglas automáticas</h3>
      <p><small>
        Las reglas «Incluir» proponen canciones; las «Excluir» las quitan. Una inclusión manual vence a una regla «Excluir»; una exclusión manual vence a todo.
        Sin reglas «Incluir» la temática solo contiene sus inclusiones manuales.
      </small></p>
      <label>Combinar las reglas «Incluir»
        <select value={mode} onChange={(e) => setMode(e.target.value as "ALL" | "ANY")}>
          <option value="ANY">Basta con que cumpla una (O)</option>
          <option value="ALL">Debe cumplir todas (Y)</option>
        </select>
      </label>
      {rules.length === 0 && <p>Sin reglas.</p>}
      {rules.map((r, i) => (
        <div className="row" key={i} role="group" aria-label={`Regla ${i + 1}`}>
          <select aria-label="Acción" value={r.mode} onChange={(e) => set(i, { mode: e.target.value as Rule["mode"] })}>
            <option value="INCLUDE">Incluir</option><option value="EXCLUDE" disabled={r.type === "ALL_LIBRARY"}>Excluir</option>
          </select>
          <select aria-label="Tipo" value={r.type} onChange={(e) => {
            const type = e.target.value as Rule["type"];
            set(i, { type, tagId: undefined, yearFrom: undefined, yearTo: undefined, mode: type === "ALL_LIBRARY" ? "INCLUDE" : r.mode });
          }}>
            <option value="TAG">Etiqueta</option><option value="YEAR_RANGE">Años</option><option value="ALL_LIBRARY">Toda la discoteca</option>
          </select>
          {r.type === "TAG" && (
            <TagSelect tags={tags} value={r.tagId ? String(r.tagId) : ""} label="Etiqueta" hideEmpty onChange={(v) => set(i, { tagId: v ? Number(v) : undefined })} />
          )}
          {r.type === "TAG" && r.invalid && <span className="badge warn" role="note">Etiqueta {r.tagName ? `«${r.tagName}» ` : ""}desactivada o fusionada</span>}
          {r.type === "YEAR_RANGE" && (
            <>
              <label className="inline">Desde<input type="number" aria-label="Año desde" min={1900} max={2100} value={r.yearFrom ?? ""} onChange={(e) => set(i, { yearFrom: e.target.value ? Number(e.target.value) : undefined })} /></label>
              <label className="inline">hasta<input type="number" aria-label="Año hasta" min={1900} max={2100} value={r.yearTo ?? ""} onChange={(e) => set(i, { yearTo: e.target.value ? Number(e.target.value) : undefined })} /></label>
            </>
          )}
          <button onClick={() => setRules(rules.filter((_, j) => j !== i))}>Quitar regla</button>
        </div>
      ))}
      <p>
        <button onClick={() => setRules([...rules, { mode: "INCLUDE", type: "TAG" }])}>Añadir regla</button>{" "}
        <button onClick={save} disabled={!dirty}>Guardar reglas</button>
      </p>
    </section>
  );
}

function ManualAdd({ themeId, apply, onChanged, fail }: { themeId: number; apply: boolean; onChanged: () => void; fail: (m: string) => void }) {
  const [q, setQ] = useState("");
  const [results, setResults] = useState<Track[]>([]);
  useEffect(() => {
    if (q.trim().length < 2) { setResults([]); return; }
    const t = setTimeout(() => {
      api<Page<Track>>(`/admin/tracks?q=${encodeURIComponent(q)}&pageSize=8`).then((p) => setResults(p.items), () => {});
    }, 300);
    return () => clearTimeout(t);
  }, [q]);
  const put = async (trackId: number, action: "INCLUDE" | "EXCLUDE") => {
    try { await api(`/admin/themes/${themeId}/overrides/${trackId}${apply ? "?apply=true" : ""}`, { method: "PUT", body: { action } }); onChanged(); } catch (e) { fail(msg(e)); }
  };
  return (
    <section aria-label="Añadir canciones a mano">
      <h3>Añadir o excluir canciones a mano</h3>
      <label>Buscar en la discoteca<input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder="título, artista o álbum (2 letras mínimo)" /></label>
      {results.length > 0 && (
        <ScrollTable label="Excepciones manuales">
          <tbody>
            {results.map((t) => (
              <tr key={t.id}>
                <td>{t.title}<br /><small>{t.artist} · {t.year ?? "s/a"}</small></td>
                <td className="actions">
                  <button aria-label={`Incluir ${t.title}`} onClick={() => put(t.id, "INCLUDE")}>Incluir</button>
                  <button aria-label={`Excluir ${t.title}`} onClick={() => put(t.id, "EXCLUDE")}>Excluir</button>
                </td>
              </tr>
            ))}
          </tbody>
        </ScrollTable>
      )}
    </section>
  );
}

function ActivateDialog({ detail, onClose, onDone }: { detail: ThemeDetail; onClose: () => void; onDone: () => void }) {
  const [preview, setPreview] = useState<Preview | null>(null);
  const [current, setCurrent] = useState("FINISH_CURRENT");
  const [adminEntries, setAdminEntries] = useState("CLEAR");
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(() => { api<Preview>(`/admin/themes/${detail.id}/preview?pageSize=1`).then(setPreview, (e) => setError(msg(e))); }, [detail.id]);
  useEffect(load, [load]);
  const blocked = preview?.warnings.some((w) => w.blocking) ?? true;

  const activate = async () => {
    if (!preview) return;
    setError(null);
    try {
      await api("/admin/sessions/activate", { method: "POST", body: { themeId: detail.id, previewHash: preview.previewHash, transition: { current, adminEntries } } });
      onDone();
    } catch (e) {
      setError(msg(e));
      if (e instanceof ApiError && e.code === "PREVIEW_STALE") load(); // se vuelve a mostrar el catálogo actualizado
    }
  };

  return (
    <div className="panel" role="dialog" aria-modal="true" aria-label="Confirmar activación">
      <h3>Activar «{detail.name}»</h3>
      {!preview ? <p>Calculando…</p> : (
        <>
          <p><strong>{preview.total}</strong> canciones votables ({preview.breakdown.rule} por reglas, {preview.breakdown.include} añadidas a mano).</p>
          {preview.warnings.map((w) => <p key={w.code + w.message} role={w.blocking ? "alert" : "note"} className={w.blocking ? "error" : ""}>⚠ {w.message}</p>)}
          <fieldset>
            <legend>Si hay una sesión en marcha, su canción actual…</legend>
            <label className="inline"><input type="radio" name="cur" checked={current === "FINISH_CURRENT"} onChange={() => setCurrent("FINISH_CURRENT")} /> termina sola</label>{" "}
            <label className="inline"><input type="radio" name="cur" checked={current === "SKIP_NOW"} onChange={() => setCurrent("SKIP_NOW")} /> se salta ahora</label>
          </fieldset>
          <fieldset>
            <legend>Canciones que el administrador añadió a la cola…</legend>
            <label className="inline"><input type="radio" name="adm" checked={adminEntries === "CLEAR"} onChange={() => setAdminEntries("CLEAR")} /> se descartan</label>{" "}
            <label className="inline"><input type="radio" name="adm" checked={adminEntries === "KEEP"} onChange={() => setAdminEntries("KEEP")} /> se conservan</label>
          </fieldset>
          <p><small>Los votos de la sesión anterior nunca pasan a la nueva (y se reembolsa el tiempo de espera).</small></p>
        </>
      )}
      {error && <p role="alert" className="error">{error}</p>}
      <p>
        <button onClick={activate} disabled={!preview || blocked}>Activar ahora</button>{" "}
        <button onClick={onClose}>Cancelar</button>
      </p>
    </div>
  );
}

export function ThemeEditor({ id, tags, onClose, onChanged, autoActivate = false }: { id: number; tags: Tag[]; onClose: () => void; onChanged: () => void; autoActivate?: boolean }) {
  const [detail, setDetail] = useState<ThemeDetail | null>(null);
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [view, setView] = useState("VOTABLE");
  const [page, setPage] = useState(0);
  const [preview, setPreview] = useState<Preview | null>(null);
  const [apply, setApply] = useState(true);
  const [activating, setActivating] = useState(autoActivate);
  const [error, setError] = useState<string | null>(null);

  const loadDetail = useCallback(async () => {
    try {
      const d = await api<ThemeDetail>(`/admin/themes/${id}`);
      setDetail(d);
      setName(d.name);
      setDescription(d.description ?? "");
    } catch (e) { setError(msg(e)); }
  }, [id]);
  const loadPreview = useCallback(() => {
    api<Preview>(`/admin/themes/${id}/preview?view=${view}&page=${page}&pageSize=${PAGE_SIZE}`).then(setPreview, (e) => setError(msg(e)));
  }, [id, view, page]);
  const refresh = useCallback(() => { loadDetail(); loadPreview(); onChanged(); }, [loadDetail, loadPreview, onChanged]);

  useEffect(() => { loadDetail(); }, [loadDetail]);
  useEffect(loadPreview, [loadPreview]);

  if (!detail) return <p>{error ?? "Cargando…"}</p>;
  const overrideOf = new Map(detail.overrides.map((o) => [o.track.id, o.action]));
  const applyNow = detail.active && apply;

  const saveInfo = async () => {
    setError(null);
    try {
      await api(`/admin/themes/${id}`, { method: "PUT", body: { name, description: description || null, matchMode: detail.matchMode } });
      refresh();
    } catch (e) { setError(msg(e)); }
  };
  const setOverride = async (trackId: number, action: "INCLUDE" | "EXCLUDE" | null) => {
    setError(null);
    const suffix = applyNow ? "?apply=true" : "";
    try {
      if (action) await api(`/admin/themes/${id}/overrides/${trackId}${suffix}`, { method: "PUT", body: { action } });
      else await api(`/admin/themes/${id}/overrides/${trackId}${suffix}`, { method: "DELETE" });
      refresh();
    } catch (e) { setError(msg(e)); }
  };

  return (
    <section aria-label={`Editar temática ${detail.name}`}>
      <p className="row">
        <button onClick={onClose}>← Volver a las temáticas</button>
        <button onClick={() => setActivating(true)} disabled={detail.archived}>Revisar y activar…</button>
      </p>
      <h2>{detail.name}{detail.active && <span className="badge">En marcha</span>}{detail.archived && <span className="badge warn">Archivada</span>}</h2>
      {error && <p role="alert" className="error">{error}</p>}
      {detail.active && (
        <label className="inline"><input type="checkbox" checked={apply} onChange={(e) => setApply(e.target.checked)} /> Aplicar las exclusiones/inclusiones a la sesión en marcha al instante (las reglas se aplican desde el aviso «Cambios sin aplicar»)</label>
      )}

      <div className="row">
        <label>Nombre<input value={name} onChange={(e) => setName(e.target.value)} maxLength={80} /></label>
        <label>Descripción<input value={description} onChange={(e) => setDescription(e.target.value)} maxLength={300} /></label>
        <button onClick={saveInfo} disabled={name === detail.name && description === (detail.description ?? "")}>Guardar datos</button>
      </div>

      <RulesEditor key={JSON.stringify(detail.rules) + detail.matchMode} detail={detail} tags={tags} onSaved={refresh} fail={setError} />
      <ManualAdd themeId={id} apply={applyNow} onChanged={refresh} fail={setError} />

      <section aria-label="Excepciones manuales">
        <h3>Excepciones manuales ({detail.overrides.length})</h3>
        {detail.overrides.length === 0 ? <p>Ninguna.</p> : (
          <ScrollTable label="Excepciones (2)">
            <tbody>
              {detail.overrides.map((o) => (
                <tr key={o.track.id}>
                  <td>{o.track.title}<br /><small>{o.track.artist}</small></td>
                  <td><span className={`badge${o.action === "EXCLUDE" ? " warn" : ""}`}>{o.action === "INCLUDE" ? "Incluida a mano" : "Excluida a mano"}</span></td>
                  <td><button aria-label={`Quitar excepción de ${o.track.title}`} onClick={() => setOverride(o.track.id, null)}>Quitar excepción</button></td>
                </tr>
              ))}
            </tbody>
          </ScrollTable>
        )}
      </section>

      <section aria-label="Vista previa del catálogo">
        <h3>Vista previa del catálogo</h3>
        {preview && (
          <>
            <p role="status" aria-label="Resumen de la vista previa">
              <strong>{preview.total}</strong> canciones votables · {preview.breakdown.rule} por reglas · {preview.breakdown.include} añadidas a mano
            </p>
            {preview.warnings.map((w) => <p key={w.code + w.message} role={w.blocking ? "alert" : "note"} className={w.blocking ? "error" : ""}>⚠ {w.message}</p>)}
            <nav className="tabs sub" aria-label="Qué mostrar">
              {Object.keys(DISCARD_LABEL).map((k) => (
                <button key={k} aria-pressed={view === k} onClick={() => { setView(k); setPage(0); }}>
                  {DISCARD_LABEL[k]} ({k === "VOTABLE" ? preview.total : preview.discarded[k] ?? 0})
                </button>
              ))}
            </nav>
            <ScrollTable label="Tabla 3">
              <thead><tr><th>Título</th><th>Artista</th><th>Año</th><th>Duración</th><th>Etiquetas</th><th></th></tr></thead>
              <tbody>
                {preview.items.items.map(({ track: t, origin }) => {
                  const o = overrideOf.get(t.id);
                  return (
                    <tr key={t.id}>
                      <td>{t.title}{origin === "INCLUDE" && <span className="badge">A mano</span>}</td>
                      <td>{t.artist || "—"}</td><td>{t.year ?? "—"}</td><td>{formatDuration(t.durationMs)}</td>
                      <td>{t.tags.map((x) => <TagChip key={x.id} tag={x} />)}</td>
                      <td className="actions">
                        {o ? <button aria-label={`Quitar excepción de ${t.title}`} onClick={() => setOverride(t.id, null)}>Quitar excepción</button> : (
                          view === "VOTABLE"
                            ? <button aria-label={`Excluir ${t.title}`} onClick={() => setOverride(t.id, "EXCLUDE")}>Excluir</button>
                            : view === "EXCLUDED_RULE" ? <button aria-label={`Incluir ${t.title}`} onClick={() => setOverride(t.id, "INCLUDE")}>Incluir igualmente</button> : null
                        )}
                      </td>
                    </tr>
                  );
                })}
                {preview.items.items.length === 0 && <tr><td colSpan={6}>No hay canciones en esta vista.</td></tr>}
              </tbody>
            </ScrollTable>
            <p className="row">
              <button disabled={page === 0} onClick={() => setPage(page - 1)}>Anterior</button>
              <span>Página {page + 1} de {Math.max(1, Math.ceil(preview.items.total / PAGE_SIZE))}</span>
              <button disabled={(page + 1) * PAGE_SIZE >= preview.items.total} onClick={() => setPage(page + 1)}>Siguiente</button>
            </p>
          </>
        )}
      </section>

      {activating && <ActivateDialog detail={detail} onClose={() => setActivating(false)} onDone={() => { setActivating(false); refresh(); }} />}
    </section>
  );
}
