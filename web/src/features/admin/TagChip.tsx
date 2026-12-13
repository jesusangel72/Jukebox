import type { TagRef } from "./types";

/** Texto blanco o negro según la luminosidad del color de fondo (contraste legible). */
function textOn(hex: string) {
  const n = parseInt(hex.slice(1), 16);
  const lum = 0.299 * (n >> 16) + 0.587 * ((n >> 8) & 255) + 0.114 * (n & 255);
  return lum > 150 ? "#000" : "#fff";
}

export function TagChip({ tag }: { tag: Pick<TagRef, "name" | "color" | "icon" | "active"> }) {
  const style = tag.color ? { background: tag.color, color: textOn(tag.color), borderColor: tag.color } : undefined;
  return (
    <span className={`chip${tag.active ? "" : " inactive"}`} style={style}>
      {tag.icon && <span aria-hidden>{tag.icon} </span>}
      {tag.name}
    </span>
  );
}
