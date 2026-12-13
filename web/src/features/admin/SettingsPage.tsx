import { useEffect, useState, type FormEvent } from "react";
import { api, ApiError } from "../../api/client";
import { CATEGORIES, CATEGORY_LABEL } from "./types";

type Settings = {
  voteIntervalMs: number;
  maxPendingTracks: number;
  tieBreak: "OLDEST_FIRST" | "LEAST_RECENTLY_PLAYED";
  trackRepeatMinutes: number;
  artistRepeatCount: number;
  showScores: boolean;
  showAdminBadge: boolean;
  autofill: boolean;
  coverAutoFetch: boolean;
  reserveLeadMs: number;
  startTimeoutMs: number;
  resumeDelayMs: number;
  minCatalogSize: number;
  publicFilterCategories: string[];
  queuePersistence: "ALWAYS" | "CLEAR_ON_RESTART";
};

function PasswordForm() {
  const [current, setCurrent] = useState("");
  const [password, setPassword] = useState("");
  const [state, setState] = useState<{ ok: boolean; text: string } | null>(null);
  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setState(null);
    try {
      await api("/admin/password", { method: "POST", body: { current, password } });
      setCurrent(""); setPassword("");
      setState({ ok: true, text: "Contraseña cambiada. Las demás sesiones abiertas se han cerrado." });
    } catch (e) { setState({ ok: false, text: e instanceof ApiError ? e.message : "Error de red" }); }
  };
  return (
    <form onSubmit={submit} aria-label="Cambiar contraseña">
      <h3>Cambiar contraseña</h3>
      <label>Contraseña actual<input type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required /></label>
      <label>Contraseña nueva (mínimo 10 caracteres)<input type="password" autoComplete="new-password" value={password} onChange={(e) => setPassword(e.target.value)} minLength={10} required /></label>
      {state && <p role={state.ok ? "status" : "alert"} className={state.ok ? "" : "error"}>{state.text}</p>}
      <button type="submit">Cambiar contraseña</button>
    </form>
  );
}

function Backup() {
  return (
    <section aria-label="Copia de seguridad">
      <h3>Copia de seguridad</h3>
      <p>Descarga toda la base de datos (etiquetas, temáticas, historial, portadas y ajustes). Contiene el hash de la contraseña de administrador: guárdala en un sitio privado.</p>
      <p><a className="button" href="/api/v1/admin/backup" download>Descargar copia</a></p>
      <p><small>Para restaurarla, cierra la app en el teléfono y sustituye el archivo de base de datos por la copia.</small></p>
    </section>
  );
}

/** Configuración de votación y cola. La validación de rangos es del servidor; aquí solo se muestran sus mensajes. */
export function SettingsPage() {
  const [s, setS] = useState<Settings | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);
  useEffect(() => { api<Settings>("/admin/settings").then(setS, (e) => setError(e instanceof ApiError ? e.message : "Error de red")); }, []);
  if (!s) return <p>{error ?? "Cargando…"}</p>;

  const set = <K extends keyof Settings>(k: K, v: Settings[K]) => { setS({ ...s, [k]: v }); setSaved(false); };
  const num = (k: keyof Settings, scale = 1) => (e: React.ChangeEvent<HTMLInputElement>) => set(k, (Number(e.target.value) * scale) as never);
  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setError(null);
    try { setS(await api<Settings>("/admin/settings", { method: "PUT", body: s })); setSaved(true); } catch (e) { setError(e instanceof ApiError ? e.message : "Error de red"); }
  };

  return (
    <>
    <form onSubmit={submit} aria-label="Configuración">
      <h2>Configuración</h2>
      <fieldset>
        <legend>Votación</legend>
        <label>Intervalo entre votos de un mismo cliente (minutos; 0 lo desactiva)
          <input type="number" min={0} max={1440} step="any" value={s.voteIntervalMs / 60000} onChange={num("voteIntervalMs", 60000)} /></label>
        <label>Máximo de canciones votadas pendientes<input type="number" min={1} max={500} value={s.maxPendingTracks} onChange={num("maxPendingTracks")} /></label>
        <label>Desempate
          <select value={s.tieBreak} onChange={(e) => set("tieBreak", e.target.value as Settings["tieBreak"])}>
            <option value="OLDEST_FIRST">La que lleva más tiempo esperando</option>
            <option value="LEAST_RECENTLY_PLAYED">La que hace más que no suena</option>
          </select></label>
        <label className="inline"><input type="checkbox" checked={s.showScores} onChange={(e) => set("showScores", e.target.checked)} /> Mostrar puntuaciones a los clientes</label>
        <label className="inline"><input type="checkbox" checked={s.showAdminBadge} onChange={(e) => set("showAdminBadge", e.target.checked)} /> Marcar las canciones elegidas por el local</label>
      </fieldset>
      <fieldset>
        <legend>Repeticiones</legend>
        <label>No repetir una canción hasta pasados (minutos; 0 lo desactiva)<input type="number" min={0} max={10080} value={s.trackRepeatMinutes} onChange={num("trackRepeatMinutes")} /></label>
        <label>No repetir artista entre las últimas N canciones (0 lo desactiva)<input type="number" min={0} max={50} value={s.artistRepeatCount} onChange={num("artistRepeatCount")} /></label>
      </fieldset>
      <fieldset>
        <legend>Cola</legend>
        <label className="inline"><input type="checkbox" checked={s.autofill} onChange={(e) => set("autofill", e.target.checked)} /> Autorrelleno cuando no hay nada pendiente</label>
        <label className="inline"><input type="checkbox" checked={s.coverAutoFetch} onChange={(e) => set("coverAutoFetch", e.target.checked)} /> Buscar en Internet la portada de los álbumes que no la traen (se envía solo «artista álbum», o «artista título» si no hay álbum, a iTunes)</label>
        <label>Reservar la siguiente (segundos antes del final)<input type="number" min={0} max={120} value={s.reserveLeadMs / 1000} onChange={num("reserveLeadMs", 1000)} /></label>
        <label>Al reiniciar, las canciones manuales pendientes…
          <select value={s.queuePersistence} onChange={(e) => set("queuePersistence", e.target.value as Settings["queuePersistence"])}>
            <option value="ALWAYS">se conservan</option><option value="CLEAR_ON_RESTART">se descartan</option>
          </select></label>
      </fieldset>
      <fieldset>
        <legend>Temáticas</legend>
        <label>Avisar si el catálogo tiene menos de (canciones)<input type="number" min={0} max={10000} value={s.minCatalogSize} onChange={num("minCatalogSize")} /></label>
        <p>Filtros que ven los clientes:</p>
        {CATEGORIES.map((c) => (
          <label className="inline" key={c}>
            <input type="checkbox" checked={s.publicFilterCategories.includes(c)}
              onChange={(e) => set("publicFilterCategories", e.target.checked ? [...s.publicFilterCategories, c] : s.publicFilterCategories.filter((x) => x !== c))} /> {CATEGORY_LABEL[c]}
          </label>
        ))}
      </fieldset>
      {error && <p role="alert" className="error">{error}</p>}
      {saved && <p role="status" aria-label="Guardado">Configuración guardada.</p>}
      <button type="submit" className="primary">Guardar</button>
    </form>
    <PasswordForm />
    <Backup />
    </>
  );
}
