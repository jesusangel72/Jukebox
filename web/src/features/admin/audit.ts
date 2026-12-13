/** Nombre legible de cada acción del registro de auditoría. Un código sin entrada se muestra tal cual. */
export const AUDIT_LABEL: Record<string, string> = {
  ADMIN_LOGIN: "Inicio de sesión",
  ADMIN_LOGIN_FAILED: "Inicio de sesión fallido",
  ADMIN_LOGOUT: "Cierre de sesión",
  ADMIN_PASSWORD_SET: "Contraseña de administrador creada",
  ADMIN_PASSWORD_CHANGED: "Contraseña de administrador cambiada",
  ADMIN_PASSWORD_CHANGE_FAILED: "Cambio de contraseña fallido",
  ADMIN_SETUP_FAILED: "Alta de administrador fallida",
  COVER_ASSIGNED: "Portada asignada",
  COVER_FETCHED: "Portada descargada",
  COVER_REMOVED: "Portada quitada",
  LIBRARY_SCAN: "Escaneo de la discoteca",
  LIBRARY_SCAN_ABORTED: "Escaneo abortado",
  LIBRARY_SCAN_FAILED: "Escaneo fallido",
  PLAYBACK_ERROR: "Error de reproducción",
  PLAYBACK_PAUSE: "Reproductor pausado",
  PLAYBACK_PAUSED_BY_FAILURES: "Pausa automática por fallos seguidos",
  PLAYBACK_RESUME: "Reproductor reanudado",
  PLAYBACK_STOP: "Reproductor detenido",
  QUEUE_MOVE: "Cola: canción movida",
  QUEUE_RECOVERED: "Cola recuperada tras un reinicio",
  QUEUE_REMOVE: "Cola: canción retirada",
  QUEUE_SKIP: "Canción saltada",
  SESSION_ACTIVATED: "Fiesta iniciada",
  SESSION_CATALOG_APPLIED: "Cambios de catálogo aplicados",
  SESSION_ENDED: "Fiesta terminada",
  SETTINGS_UPDATED: "Configuración cambiada",
  TAG_ACTIVATED: "Etiqueta activada",
  TAG_CREATED: "Etiqueta creada",
  TAG_DEACTIVATED: "Etiqueta desactivada",
  TAG_MERGED: "Etiquetas fusionadas",
  TAG_UPDATED: "Etiqueta editada",
  THEMES_SEEDED: "Temáticas iniciales creadas",
  THEME_CREATED: "Temática creada",
  THEME_DUPLICATED: "Temática duplicada",
  THEME_OVERRIDE_CLEARED: "Excepción de temática quitada",
  THEME_OVERRIDE_SET: "Excepción de temática añadida",
  THEME_RULES_SET: "Reglas de temática guardadas",
  THEME_UPDATED: "Temática editada",
  TRACKS_TAGGED: "Pistas etiquetadas",
  TRACK_FILES_DELETED: "Archivos de pistas borrados",
  TRACKS_DELETED: "Pistas borradas de la discoteca",
  TRACK_PLAY_ERROR: "Pista no disponible por errores",
  TRACK_RELINKED: "Pista reenlazada",
  TRACK_UPDATED: "Pista editada",
};

const FIELD: Record<string, string> = {
  state: "estado", added: "nuevas", updated: "actualizadas", moved: "movidas", missing: "desaparecidas", duplicates: "duplicadas", errors: "errores",
};
const STATE: Record<string, string> = { DONE: "terminado", ABORTED: "abortado", FAILED: "fallido", RUNNING: "en curso" };
const CURRENT: Record<string, string> = { FINISH_CURRENT: "la canción actual termina sola", SKIP_NOW: "se salta la canción actual" };
const ENTRIES: Record<string, string> = { CLEAR: "se descartan las manuales", KEEP: "se conservan las manuales" };

/** Detalle legible: el servidor guarda `k:v, k:v` y el `toString` de la transición; las filas ya guardadas no se pueden reescribir. */
export function auditDetail(details?: string): string {
  if (!details) return "";
  const t = details.replace(/Transition\(current=(\w+), adminEntries=(\w+)\)/, (_, c: string, a: string) => `${CURRENT[c] ?? c}; ${ENTRIES[a] ?? a}`);
  if (!/^\w+:[^,]*(, \w+:[^,]*)*$/.test(t) || !Object.keys(FIELD).some((k) => t.startsWith(`${k}:`))) return t;
  return t.split(", ").map((kv) => {
    const [k, v] = kv.split(":");
    return k === "state" ? `${FIELD[k]}: ${STATE[v] ?? v}` : `${FIELD[k] ?? k}: ${v}`;
  }).join(" · ");
}
