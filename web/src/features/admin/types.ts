export type TagRef = { id: number; name: string; category: string; color?: string; icon?: string; active: boolean; source?: string };

export type Tag = {
  id: number;
  name: string;
  category: string;
  description?: string;
  color?: string;
  icon?: string;
  active: boolean;
  trackCount: number;
};

export type Track = {
  id: number;
  title: string;
  artist: string;
  album: string;
  durationMs: number;
  year?: number;
  releaseYearManual?: number;
  available: boolean;
  unavailableReason?: string;
  blocked: boolean;
  blockReason?: string;
  tags: TagRef[];
};

export type Page<T> = { items: T[]; page: number; pageSize: number; total: number };

export type Scan = {
  state: "IDLE" | "RUNNING" | "DONE" | "ABORTED" | "FAILED";
  total: number;
  processed: number;
  added: number;
  updated: number;
  moved: number;
  missing: number;
  duplicates: number;
  errors: number;
  message?: string;
};

export type RelinkCandidates = { track: Track; candidates: Track[] };

/** Metadatos de MusicBrainz para una pista y las etiquetas de género/década añadidas. */
export type MetadataResult = { found: boolean; year?: number; genres: string[]; tagsAdded: string[]; track: Track };

/** Progreso de la búsqueda de metadatos en lote (una pista cada segundo). */
export type MetadataBatch = { state: "IDLE" | "RUNNING" | "DONE"; total: number; processed: number; tagged: number; notFound: number; errors: number };

/** Álbum (o canción suelta) sin portada; `trackId` es una pista cualquiera para gestionarla. `pending` = aún sin buscar. */
export type MissingCover = { trackId: number; artist: string; album: string; title: string; pending: boolean };

export const CATEGORY_LABEL: Record<string, string> = {
  GENRE: "Género",
  DECADE: "Década",
  MOOD: "Ambiente",
  ENERGY: "Energía",
  DANCEABILITY: "Bailable",
  LANGUAGE: "Idioma",
  OCCASION: "Ocasión",
  CUSTOM: "Personalizadas",
};

export const CATEGORIES = Object.keys(CATEGORY_LABEL);

export function formatDuration(ms: number) {
  if (!ms) return "–";
  const s = Math.round(ms / 1000);
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
}

export type Rule = {
  mode: "INCLUDE" | "EXCLUDE";
  type: "TAG" | "YEAR_RANGE" | "ALL_LIBRARY";
  tagId?: number;
  yearFrom?: number;
  yearTo?: number;
  invalid?: boolean;
  tagName?: string;
};

export type ThemeSummary = {
  id: number;
  name: string;
  description?: string;
  matchMode: "ALL" | "ANY";
  archived: boolean;
  ruleCount: number;
  overrideCount: number;
  active: boolean;
  votable?: number;
  updatedAt: number;
};

export type Override = { action: "INCLUDE" | "EXCLUDE"; createdAt: number; track: Track };

export type ThemeDetail = {
  id: number;
  name: string;
  description?: string;
  matchMode: "ALL" | "ANY";
  archived: boolean;
  active: boolean;
  rules: Rule[];
  overrides: Override[];
};

export type Warning = { code: string; message: string; blocking: boolean };

export type PreviewItem = { track: Track; origin: "RULE" | "INCLUDE"; discard?: string };

export type Preview = {
  total: number;
  selected: number;
  breakdown: { rule: number; include: number };
  discarded: Record<string, number>;
  warnings: Warning[];
  previewHash: string;
  view: string;
  items: Page<PreviewItem>;
};

export type SessionInfo = {
  id: number;
  themeId: number;
  themeName: string;
  description?: string;
  status: "ACTIVE" | "ENDED";
  startedAt: number;
  endedAt?: number;
  endReason?: string;
  catalogVersion: number;
  selected: number;
  votable: number;
};

export type Pending = { added: number; removed: number; addedTracks: Track[]; removedTracks: Track[]; previewHash: string; warnings: Warning[] };

export type CurrentSession = { session: SessionInfo | null; pending?: Pending };

export const DISCARD_LABEL: Record<string, string> = {
  VOTABLE: "Votables",
  EXCLUDED_MANUAL: "Excluidas a mano",
  EXCLUDED_RULE: "Excluidas por regla",
  UNAVAILABLE: "No disponibles",
  BLOCKED: "Bloqueadas",
};
