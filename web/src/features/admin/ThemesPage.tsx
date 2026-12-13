import { ScrollTable } from "./ScrollTable";
import { useCallback, useEffect, useState, type FormEvent } from "react";
import { api, ApiError } from "../../api/client";
import { useEvents } from "../../hooks/useEvents";
import { ThemeEditor } from "./ThemeEditor";
import type { CurrentSession, Page, SessionInfo, Tag, ThemeSummary } from "./types";

const msg = (e: unknown) => (e instanceof ApiError ? e.message : "Error de red");
const when = (ms: number) => new Date(ms).toLocaleString();

function SessionBanner({ current, onChanged, fail }: { current: CurrentSession; onChanged: () => void; fail: (m: string) => void }) {
  const [open, setOpen] = useState(false);
  const { session, pending } = current;
  if (!session) return <p role="status" aria-label="Sesión en marcha" className="scan">No hay ninguna sesión en marcha: los clientes no pueden votar. Activa una temática.</p>;
  const changes = pending ? pending.added + pending.removed : 0;

  const run = async (fn: () => Promise<unknown>) => { try { await fn(); setOpen(false); onChanged(); } catch (e) { fail(msg(e)); } };
  return (
    <div role="status" aria-label="Sesión en marcha" className="scan">
      <strong>En marcha: {session.themeName}</strong> · {session.votable} canciones votables · versión {session.catalogVersion} · desde {when(session.startedAt)}{" "}
      <button onClick={() => { if (confirm(`¿Terminar la sesión «${session.themeName}»? Los clientes dejarán de poder votar.`)) run(() => api("/admin/sessions/end", { method: "POST", body: {} })); }}>Terminar sesión</button>
      {pending && changes > 0 && (
        <div role="region" aria-label="Cambios sin aplicar">
          <strong>Cambios sin aplicar:</strong> entrarían {pending.added} y saldrían {pending.removed}{" "}
          <button onClick={() => setOpen(!open)}>{open ? "Ocultar" : "Revisar"}</button>{" "}
          <button onClick={() => run(() => api("/admin/sessions/current/apply", { method: "POST", body: { previewHash: pending.previewHash } }))}>Aplicar a la sesión</button>
          {open && (
            <div>
              {pending.warnings.map((w) => <p key={w.code + w.message} className={w.blocking ? "error" : ""}>⚠ {w.message}</p>)}
              {pending.addedTracks.length > 0 && <p><strong>Entran:</strong> {pending.addedTracks.map((t) => t.title).join(", ")}{pending.added > pending.addedTracks.length && "…"}</p>}
              {pending.removedTracks.length > 0 && <p><strong>Salen:</strong> {pending.removedTracks.map((t) => t.title).join(", ")}{pending.removed > pending.removedTracks.length && "…"}</p>}
              <small>La canción que suena no se interrumpe.</small>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function History() {
  const [items, setItems] = useState<SessionInfo[]>([]);
  useEffect(() => { api<Page<SessionInfo>>("/admin/sessions?pageSize=20").then((p) => setItems(p.items), () => {}); }, []);
  return (
    <section aria-label="Historial de sesiones">
      {items.length === 0 ? <p>Todavía no se ha activado ninguna sesión.</p> : (
        <ScrollTable label="Temáticas">
          <thead><tr><th>Temática</th><th>Inicio</th><th>Fin</th><th>Motivo</th><th>Canciones</th></tr></thead>
          <tbody>
            {items.map((s) => (
              <tr key={s.id}>
                <td>{s.themeName}{s.status === "ACTIVE" && <span className="badge">En marcha</span>}</td>
                <td>{when(s.startedAt)}</td><td>{s.endedAt ? when(s.endedAt) : "—"}</td>
                <td>{{ REPLACED: "Sustituida por otra", MANUAL: "Terminada a mano" }[s.endReason ?? ""] ?? ""}</td>
                <td>{s.selected} (v{s.catalogVersion})</td>
              </tr>
            ))}
          </tbody>
        </ScrollTable>
      )}
    </section>
  );
}

export function ThemesPage() {
  const [themes, setThemes] = useState<ThemeSummary[]>([]);
  const [current, setCurrent] = useState<CurrentSession>({ session: null });
  const [tags, setTags] = useState<Tag[]>([]);
  const [openId, setOpenId] = useState<number | null>(null);
  const [activateOnOpen, setActivateOnOpen] = useState(false); // «Activar…» en la lista abre el editor ya con el diálogo de activación
  const [minCatalog, setMinCatalog] = useState(0);
  const [view, setView] = useState<"themes" | "history">("themes");
  const [showArchived, setShowArchived] = useState(false);
  const [name, setName] = useState("");
  const [error, setError] = useState<string | null>(null);

  const reload = useCallback(() => {
    api<ThemeSummary[]>("/admin/themes").then(setThemes, (e) => setError(msg(e)));
    api<CurrentSession>("/admin/sessions/current").then(setCurrent, () => {});
    api<Tag[]>("/admin/tags").then(setTags, () => {});
    api<{ minCatalogSize: number }>("/admin/settings").then((s) => setMinCatalog(s.minCatalogSize), () => {});
  }, []);
  useEffect(reload, [reload]);
  useEvents("/api/v1/admin/ws", true, reload, (e) => {
    if (["themes.updated", "session.updated", "catalog.updated", "tags.updated", "library.updated"].includes(e.type)) reload();
  });

  const create = async (ev: FormEvent) => {
    ev.preventDefault();
    setError(null);
    try {
      const t = await api<{ id: number }>("/admin/themes", { method: "POST", body: { name } });
      setName("");
      reload();
      open(t.id);
    } catch (e) { setError(msg(e)); }
  };
  const act = async (fn: () => Promise<unknown>) => { setError(null); try { await fn(); reload(); } catch (e) { setError(msg(e)); } };

  const open = (id: number, activate = false) => { setActivateOnOpen(activate); setOpenId(id); };
  if (openId !== null) return <ThemeEditor id={openId} tags={tags} autoActivate={activateOnOpen} onClose={() => { setOpenId(null); reload(); }} onChanged={reload} />;

  return (
    <>
      <h2>Temáticas</h2>
      <SessionBanner current={current} onChanged={reload} fail={setError} />
      {error && <p role="alert" className="error">{error}</p>}
      <nav className="tabs sub" aria-label="Vista de temáticas">
        <button aria-pressed={view === "themes"} onClick={() => setView("themes")}>Temáticas</button>
        <button aria-pressed={view === "history"} onClick={() => setView("history")}>Historial de sesiones</button>
      </nav>
      {view === "history" ? <History /> : (
        <>
          <form onSubmit={create} className="row" aria-label="Crear temática">
            <label>Nueva temática<input value={name} onChange={(e) => setName(e.target.value)} required maxLength={80} placeholder="p. ej. Noche de salsa" /></label>
            <button type="submit">Crear</button>
            <label className="inline"><input type="checkbox" checked={showArchived} onChange={(e) => setShowArchived(e.target.checked)} /> Ver archivadas</label>
          </form>
          <ScrollTable label="Vista previa del catálogo">
            <thead><tr><th>Temática</th><th>Reglas</th><th>Excepciones</th><th></th></tr></thead>
            <tbody>
              {themes.filter((t) => showArchived || !t.archived || t.active).map((t) => (
                <tr key={t.id} className={t.archived ? "dim" : ""}>
                  <td>{t.name}{t.active && <span className="badge">En marcha</span>}{t.archived && <span className="badge warn">Archivada</span>}
                    {t.votable != null && t.votable < minCatalog && <span className="badge warn" title={`Se recomiendan al menos ${minCatalog}`}>Solo {t.votable} votables</span>}
                    {t.description && <><br /><small>{t.description}</small></>}</td>
                  <td>{t.ruleCount}</td><td>{t.overrideCount}</td>
                  <td className="actions">
                    <button aria-label={`Abrir ${t.name}`} onClick={() => open(t.id)}>Abrir</button>
                    {!t.archived && !t.active && <button className="primary" aria-label={`Activar ${t.name}`} onClick={() => open(t.id, true)}>Activar…</button>}
                    <button aria-label={`Duplicar ${t.name}`} onClick={() => act(() => api(`/admin/themes/${t.id}/duplicate`, { method: "POST", body: {} }))}>Duplicar</button>
                    <button aria-label={`${t.archived ? "Restaurar" : "Archivar"} ${t.name}`} onClick={() => act(() => api(`/admin/themes/${t.id}/${t.archived ? "unarchive" : "archive"}`, { method: "POST" }))}>
                      {t.archived ? "Restaurar" : "Archivar"}
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </ScrollTable>
        </>
      )}
    </>
  );
}
