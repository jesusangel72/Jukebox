import { expect, test } from "@playwright/test";

test("la web pública carga y habla con el servidor", async ({ page }) => {
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Jukebox" })).toBeVisible();
  await expect(page.getByText("Servidor: ok, base de datos: ok")).toBeVisible();
});

test("/admin carga el chunk de administración y pide sesión", async ({ page }) => {
  await page.goto("/admin");
  await expect(page.getByRole("heading", { name: "Jukebox · Administración" })).toBeVisible();
  await expect(page.getByRole("form", { name: "Iniciar sesión" })).toBeVisible();
});

test("la web pública no descarga el código de administración", async ({ page }) => {
  const scripts: string[] = [];
  page.on("request", (r) => r.resourceType() === "script" && scripts.push(r.url()));
  await page.goto("/");
  await expect(page.getByText(/Servidor: ok/)).toBeVisible();
  await expect(page.getByText(/Tiempo real: conectado/)).toBeVisible();
  expect(scripts.some((u) => u.includes("AdminApp"))).toBe(false);
});

test("las rutas /api desconocidas devuelven 404, no la SPA", async ({ request }) => {
  expect((await request.get("/api/v1/nope")).status()).toBe(404);
});

test("la API de administración no responde sin sesión", async ({ request }) => {
  for (const path of ["/api/v1/admin/status", "/api/v1/admin/audit", "/api/v1/admin/state"]) {
    const res = await request.get(path);
    expect(res.status(), path).toBe(401);
    expect((await res.json()).error.code).toBe("UNAUTHENTICATED");
  }
});

test("GET /api/v1/state devuelve epoch y seq", async ({ request }) => {
  const body = await (await request.get("/api/v1/state")).json();
  expect(typeof body.epoch).toBe("string");
  expect(typeof body.seq).toBe("number"); // otras pruebas ya han publicado eventos en este servidor
});
