import { StrictMode, Suspense, lazy } from "react";
import { createRoot } from "react-dom/client";
import { UserApp } from "./pages/UserApp";
import "./styles.css";

// El código de administración va en un chunk aparte: los clientes públicos no lo descargan.
const AdminApp = lazy(() => import("./features/admin/AdminApp"));
const ScreenApp = lazy(() => import("./pages/ScreenApp")); // pantalla del local (/proximas)
const isScreen = location.pathname === "/proximas" || location.pathname === "/proximas/";
const isAdmin = location.pathname === "/admin" || location.pathname.startsWith("/admin/");

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    {isAdmin ? (
      <Suspense fallback={<p>Cargando…</p>}>
        <AdminApp />
      </Suspense>
    ) : isScreen ? (
      <Suspense fallback={null}>
        <ScreenApp />
      </Suspense>
    ) : (
      <UserApp />
    )}
  </StrictMode>,
);
