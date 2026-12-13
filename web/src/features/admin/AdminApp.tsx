import { useCallback, useEffect, useState, type FormEvent } from "react";
import { api, ApiError, SIGNED_OUT } from "../../api/client";
import { Dashboard } from "./Dashboard";
import { LibraryPage } from "./LibraryPage";
import { QueuePage } from "./QueuePage";
import { SettingsPage } from "./SettingsPage";
import { TagsPage } from "./TagsPage";
import { ThemesPage } from "./ThemesPage";

function errorText(e: unknown) {
  if (e instanceof ApiError) {
    const wait = e.retryAfterMs ? ` (reintenta en ${Math.ceil(e.retryAfterMs / 1000)} s)` : "";
    return `${e.message}${wait}`;
  }
  return "Error de red";
}

function LoginForm({ onDone }: { onDone: () => void }) {
  const [mode, setMode] = useState<"login" | "setup">("login");
  const [password, setPassword] = useState("");
  const [code, setCode] = useState("");
  const [error, setError] = useState<string | null>(null);

  const submit = async (ev: FormEvent) => {
    ev.preventDefault();
    setError(null);
    try {
      if (mode === "setup") await api("/auth/setup", { method: "POST", body: { code, password } });
      await api("/auth/login", { method: "POST", body: { password } });
      onDone();
    } catch (e) {
      setError(errorText(e));
    }
  };

  return (
    <form onSubmit={submit} aria-label={mode === "login" ? "Iniciar sesión" : "Crear contraseña"}>
      <h2>{mode === "login" ? "Iniciar sesión" : "Crear contraseña de administrador"}</h2>
      {mode === "setup" && (
        <label>
          Código de alta (se muestra en el teléfono anfitrión)
          <input value={code} onChange={(e) => setCode(e.target.value)} inputMode="numeric" autoComplete="one-time-code" required />
        </label>
      )}
      <label>
        Contraseña {mode === "setup" && "(mínimo 10 caracteres)"}
        <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete={mode === "login" ? "current-password" : "new-password"} required />
      </label>
      {error && <p role="alert" className="error">{error}</p>}
      <button type="submit">{mode === "login" ? "Entrar" : "Crear y entrar"}</button>{" "}
      <button type="button" className="link" onClick={() => setMode(mode === "login" ? "setup" : "login")}>
        {mode === "login" ? "Primera vez / restablecer" : "Ya tengo contraseña"}
      </button>
    </form>
  );
}

const TABS = [["panel", "Panel"], ["biblioteca", "Discoteca"], ["etiquetas", "Etiquetas"], ["tematicas", "Temáticas"], ["cola", "Cola"], ["configuracion", "Configuración"]] as const;
type Tab = (typeof TABS)[number][0];

function Panel({ onLogout }: { onLogout: () => void }) {
  const initial = (location.hash.slice(1) as Tab) || "panel";
  const [tab, setTab] = useState<Tab>(TABS.some(([k]) => k === initial) ? initial : "panel");
  const go = (t: Tab) => { setTab(t); history.replaceState(null, "", `#${t}`); };
  const logout = async () => {
    await api("/admin/logout", { method: "POST" });
    onLogout();
  };
  return (
    <>
      <nav className="tabs" aria-label="Secciones de administración">
        {TABS.map(([key, label]) => (
          <button key={key} aria-current={tab === key ? "page" : undefined} onClick={() => go(key)}>{label}</button>
        ))}
        <button className="link push" onClick={logout}>Cerrar sesión</button>
      </nav>
      {tab === "panel" && <Dashboard onLogout={onLogout} onNavigate={(t) => go(t as Tab)} />}
      {tab === "biblioteca" && <LibraryPage />}
      {tab === "etiquetas" && <TagsPage />}
      {tab === "tematicas" && <ThemesPage />}
      {tab === "cola" && <QueuePage />}
      {tab === "configuracion" && <SettingsPage />}
    </>
  );
}

export default function AdminApp() {
  const [auth, setAuth] = useState<"checking" | "in" | "out">("checking");
  const check = useCallback(() => {
    api("/admin/me").then(() => setAuth("in"), () => setAuth("out"));
  }, []);
  useEffect(check, [check]);
  // Cualquier llamada de administración que reciba 401 (sesión caducada o cerrada en otro sitio) devuelve al inicio de sesión.
  useEffect(() => {
    const out = () => setAuth("out");
    window.addEventListener(SIGNED_OUT, out);
    return () => window.removeEventListener(SIGNED_OUT, out);
  }, []);

  return (
    <main>
      <h1>Jukebox · Administración</h1>
      {auth === "checking" && <p role="status">Comprobando sesión…</p>}
      {auth === "out" && <LoginForm onDone={check} />}
      {auth === "in" && <Panel onLogout={() => setAuth("out")} />}
    </main>
  );
}
