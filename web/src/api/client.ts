export type Health = { status: string; db: string };

/** Evento de `window` cuando una llamada de administración recibe 401: la interfaz vuelve al inicio de sesión. */
export const SIGNED_OUT = "jukebox:signed-out";

export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string,
    message: string,
    public retryAfterMs?: number,
  ) {
    super(message);
  }
}

/** Llamada JSON al servidor; los errores llegan como ApiError con el código estable del servidor. */
export async function api<T = unknown>(path: string, init: { method?: string; body?: unknown; headers?: Record<string, string> } = {}): Promise<T> {
  const res = await fetch(`/api/v1${path}`, {
    method: init.method ?? "GET",
    headers: { ...(init.body === undefined ? {} : { "Content-Type": "application/json" }), ...init.headers },
    body: init.body === undefined ? undefined : JSON.stringify(init.body),
  });
  if (res.status === 204) return undefined as T;
  const data = await res.json().catch(() => null);
  if (!res.ok) {
    if (res.status === 401 && path.startsWith("/admin")) window.dispatchEvent(new Event(SIGNED_OUT));
    const e = data?.error;
    throw new ApiError(res.status, e?.code ?? "UNKNOWN", e?.message ?? `HTTP ${res.status}`, e?.retryAfterMs);
  }
  return data as T;
}

export const getHealth = () => api<Health>("/health");

/** Sube un archivo tal cual (cuerpo binario) con PUT; los errores llegan como ApiError igual que en [api]. */
export async function putFile(path: string, file: Blob): Promise<void> {
  const res = await fetch(`/api/v1${path}`, { method: "PUT", headers: { "Content-Type": file.type || "application/octet-stream" }, body: file });
  if (res.ok) return;
  const e = (await res.json().catch(() => null))?.error;
  throw new ApiError(res.status, e?.code ?? "UNKNOWN", e?.message ?? `HTTP ${res.status}`, e?.retryAfterMs);
}

