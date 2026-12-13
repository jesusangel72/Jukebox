import { useState } from "react";
import type { Track } from "../api/types";

// Pistas cuya portada ya dio 404 en esta versión: no se vuelve a pedir cada vez que se repinta la fila (cada 404 es ruido en red y consola).
const missing = new Set<string>();

function CoverImg({ track, ver, className }: { track: Pick<Track, "id" | "album">; ver: number; className: string }) {
  const key = `${track.id}:${ver}`;
  const [failed, setFailed] = useState(missing.has(key)); // 404 = el álbum no tiene portada
  if (failed) return <div className={`cover ph ${className}`} aria-hidden="true">♪</div>;
  return (
    <img
      className={`cover ${className}`}
      src={`/api/v1/cover/${track.id}?v=${ver}`}
      alt={track.album ? `Portada de ${track.album}` : "Portada"}
      decoding="async"
      onError={() => { missing.add(key); setFailed(true); }}
    />
  );
}

/** Portada del álbum de la pista, o un marcador si no hay. `ver` fuerza a pedirla de nuevo cuando el administrador la cambia. */
export function Cover({ track, ver, className = "" }: { track: Pick<Track, "id" | "album">; ver: number; className?: string }) {
  return <CoverImg key={`${track.id}:${ver}`} track={track} ver={ver} className={className} />;
}
