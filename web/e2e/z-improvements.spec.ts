import { expect, test, type Page } from "@playwright/test";

const PASSWORD = "contraseña-de-pruebas";

async function login(page: Page) {
  await page.goto("/admin");
  await page.getByLabel(/^Contraseña/).fill(PASSWORD);
  await page.getByRole("button", { name: "Entrar" }).click();
  const nav = page.getByRole("navigation", { name: "Secciones de administración" });
  if (!(await nav.isVisible({ timeout: 1500 }).catch(() => false))) {
    await page.getByRole("button", { name: "Primera vez / restablecer" }).click();
    await page.getByLabel(/Código de alta/).fill("12345678");
    await page.getByLabel(/^Contraseña/).fill(PASSWORD);
    await page.getByRole("button", { name: "Crear y entrar" }).click();
  }
  await expect(nav).toBeVisible();
}

test("administración: activar desde la lista, auditoría legible, copia y cambio de contraseña", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await login(page);
  await page.request.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await page.request.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  await page.request.post("/api/v1/admin/sessions/end", { data: {} });

  const name = `Activar E2E ${Date.now()}`;
  await page.request.post("/api/v1/admin/themes", { data: { name, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } });
  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  await page.getByRole("button", { name: `Activar ${name}` }).click();
  const dialog = page.getByRole("dialog", { name: "Confirmar activación" });
  await expect(dialog).not.toContainText("Fase 5");
  await dialog.getByRole("button", { name: "Activar ahora" }).click();
  await page.getByRole("button", { name: /Volver a las temáticas/ }).click();
  await expect(page.getByRole("status", { name: "Sesión en marcha" })).toContainText(name);
  await page.request.post("/api/v1/admin/sessions/end", { data: {} });

  await page.getByRole("button", { name: "Panel", exact: true }).click();
  const audit = page.getByRole("region", { name: "Tabla de auditoría" });
  await expect(audit).toContainText("la canción actual termina sola");
  await expect(audit).not.toContainText("Transition(");

  await page.getByRole("button", { name: "Configuración", exact: true }).click();
  await expect(page.getByRole("link", { name: "Descargar copia" })).toHaveAttribute("href", "/api/v1/admin/backup");
  expect((await page.request.get("/api/v1/admin/backup")).headers()["content-disposition"]).toContain("jukebox-");
  // La contraseña actual incorrecta no cambia nada (no se cambia la buena: otros tests la usan).
  await page.getByLabel("Contraseña actual").fill("incorrecta-incorrecta");
  await page.getByLabel(/^Contraseña nueva/).fill("otra-contraseña-larga");
  await page.getByRole("button", { name: "Cambiar contraseña" }).click();
  await expect(page.getByRole("alert")).toContainText("incorrecta");
});

test("web pública: portada y cuenta atrás fija tras votar", async ({ browser }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  const admin = await browser.newPage();
  await login(admin);
  const settings = await (await admin.request.get("/api/v1/admin/settings")).json();
  await admin.request.put("/api/v1/admin/settings", { data: { ...settings, voteIntervalMs: 600000 } });
  await admin.request.post("/api/v1/admin/sessions/end", { data: {} });
  const theme = await (await admin.request.post("/api/v1/admin/themes", { data: { name: `Mejoras E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.request.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  await admin.request.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } });

  const ctx = await browser.newContext({ baseURL: info.project.use.baseURL, extraHTTPHeaders: { "X-Dev-Client-Ip": "10.9.8.7" } });
  const user = await ctx.newPage();
  await user.goto("/");
  const row = user.getByRole("listitem").filter({ has: user.getByRole("button", { name: /^Votar / }) }).first();
  await expect(row.getByRole("img").or(row.locator(".cover.ph"))).toBeVisible();
  await row.getByRole("button", { name: /^Votar / }).click();
  await expect(row).toHaveClass(/voted/);
  await expect(user.getByText(/Próximo voto en \d+:\d\d/)).toBeVisible();
  await expect(row.getByRole("button")).toBeDisabled();
  await ctx.close();
  await admin.request.post("/api/v1/admin/sessions/end", { data: {} });
  await admin.request.put("/api/v1/admin/settings", { data: settings });
  await admin.close();
});
