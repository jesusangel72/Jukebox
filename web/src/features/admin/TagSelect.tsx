import { CATEGORIES, CATEGORY_LABEL, type Tag } from "./types";

/** `hideEmpty`: para filtrar y para reglas, una etiqueta sin pistas no sirve (la seleccionada se conserva para no desaparecer bajo el cursor). */
export function TagSelect({ tags, value, onChange, label, hideEmpty = false }: { tags: Tag[]; value: string; onChange: (v: string) => void; label: string; hideEmpty?: boolean }) {
  return (
    <select aria-label={label} value={value} onChange={(e) => onChange(e.target.value)}>
      <option value="">{label}…</option>
      {CATEGORIES.map((c) => {
        const inCat = tags.filter((t) => t.category === c && t.active && (!hideEmpty || t.trackCount > 0 || String(t.id) === value));
        return inCat.length === 0 ? null : (
          <optgroup key={c} label={CATEGORY_LABEL[c]}>
            {inCat.map((t) => <option key={t.id} value={t.id}>{t.name} ({t.trackCount})</option>)}
          </optgroup>
        );
      })}
    </select>
  );
}
