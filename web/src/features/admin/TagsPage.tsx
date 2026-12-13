import { ScrollTable } from "./ScrollTable";
import { useCallback, useEffect, useState, type FormEvent } from "react";
import { api, ApiError } from "../../api/client";
import { TagChip } from "./TagChip";
import { CATEGORIES, CATEGORY_LABEL, type Tag } from "./types";

function msg(e: unknown) {
  return e instanceof ApiError ? e.message : "Error de red";
}

function TagRow({ tag, siblings, reload, fail }: { tag: Tag; siblings: Tag[]; reload: () => void; fail: (m: string) => void }) {
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState(tag.name);
  const [color, setColor] = useState(tag.color ?? "");
  const [mergeInto, setMergeInto] = useState("");
  const run = async (fn: () => Promise<unknown>) => {
    try {
      await fn();
      setEditing(false);
      reload();
    } catch (e) {
      fail(msg(e));
    }
  };

  return (
    <tr>
      <td>
        {editing ? (
          <>
            <input aria-label={`Nombre de ${tag.name}`} value={name} onChange={(e) => setName(e.target.value)} />
            <input aria-label={`Color de ${tag.name}`} type="color" value={color || "#888888"} onChange={(e) => setColor(e.target.value)} />
          </>
        ) : (
          <TagChip tag={tag} />
        )}
      </td>
      <td>{tag.trackCount}</td>
      <td className="actions">
        {editing ? (
          <>
            <button onClick={() => run(() => api(`/admin/tags/${tag.id}`, { method: "PUT", body: { name, color: color || null, description: tag.description, icon: tag.icon } }))}>Guardar</button>
            <button onClick={() => setEditing(false)}>Cancelar</button>
          </>
        ) : (
          <>
            <button onClick={() => setEditing(true)}>Editar</button>
            <button onClick={() => run(() => api(`/admin/tags/${tag.id}/${tag.active ? "deactivate" : "activate"}`, { method: "POST" }))}>
              {tag.active ? "Desactivar" : "Activar"}
            </button>
            {siblings.length > 0 && (
              <>
                <select aria-label={`Fusionar ${tag.name} en`} value={mergeInto} onChange={(e) => setMergeInto(e.target.value)}>
                  <option value="">Fusionar en…</option>
                  {siblings.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
                </select>
                {mergeInto && (
                  <button
                    onClick={() => {
                      if (confirm(`Mover ${tag.trackCount} pistas de «${tag.name}» a la etiqueta elegida y retirar «${tag.name}»?`)) {
                        run(() => api(`/admin/tags/${tag.id}/merge`, { method: "POST", body: { intoTagId: Number(mergeInto) } }));
                      }
                    }}
                  >
                    Fusionar
                  </button>
                )}
              </>
            )}
          </>
        )}
      </td>
    </tr>
  );
}

export function TagsPage() {
  const [tags, setTags] = useState<Tag[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [name, setName] = useState("");
  const [category, setCategory] = useState("CUSTOM");
  const [useColor, setUseColor] = useState(false);
  const [color, setColor] = useState("#3b82f6");

  const reload = useCallback(() => {
    api<Tag[]>("/admin/tags").then(setTags, (e) => setError(msg(e)));
  }, []);
  useEffect(reload, [reload]);

  const create = async (ev: FormEvent) => {
    ev.preventDefault();
    setError(null);
    try {
      await api("/admin/tags", { method: "POST", body: { name, category, color: useColor ? color : null } });
      setName("");
      reload();
    } catch (e) {
      setError(msg(e));
    }
  };

  return (
    <>
      <h2>Etiquetas</h2>
      <form onSubmit={create} className="row" aria-label="Crear etiqueta">
        <label>Nombre<input value={name} onChange={(e) => setName(e.target.value)} required maxLength={50} /></label>
        <label>Categoría
          <select value={category} onChange={(e) => setCategory(e.target.value)}>
            {CATEGORIES.map((c) => <option key={c} value={c}>{CATEGORY_LABEL[c]}</option>)}
          </select>
        </label>
        <label className="inline"><input type="checkbox" checked={useColor} onChange={(e) => setUseColor(e.target.checked)} /> Color
          {useColor && <input type="color" aria-label="Color de la etiqueta" value={color} onChange={(e) => setColor(e.target.value)} />}
        </label>
        <button type="submit">Crear</button>
      </form>
      {error && <p role="alert" className="error">{error}</p>}

      {CATEGORIES.map((cat) => {
        const inCat = tags.filter((t) => t.category === cat);
        if (inCat.length === 0) return null;
        return (
          <section key={cat} aria-label={CATEGORY_LABEL[cat]}>
            <h3>{CATEGORY_LABEL[cat]}</h3>
            <ScrollTable label="Etiquetas">
              <thead><tr><th>Etiqueta</th><th>Pistas</th><th>Acciones</th></tr></thead>
              <tbody>
                {inCat.map((t) => (
                  <TagRow key={`${t.id}-${t.name}-${t.active}`} tag={t} siblings={inCat.filter((s) => s.id !== t.id && s.active)} reload={reload} fail={setError} />
                ))}
              </tbody>
            </ScrollTable>
          </section>
        );
      })}
    </>
  );
}
