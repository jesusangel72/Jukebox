import { expect, test, type APIRequestContext, type Browser, type Page } from "@playwright/test";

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

/** Un “móvil” distinto = una IP distinta (el servidor de pruebas acepta X-Dev-Client-Ip; el real, nunca). */
async function phone(browser: Browser, baseURL: string, ip: string) {
  const context = await browser.newContext({ baseURL, extraHTTPHeaders: { "X-Dev-Client-Ip": ip } });
  const page = await context.newPage();
  await page.goto("/");
  return { page, context, request: context.request };
}

async function trackId(request: APIRequestContext, q: string) {
  const res = await request.get(`/api/v1/admin/tracks?q=${encodeURIComponent(q)}`);
  return (await res.json()).items[0].id as number;
}

test("votación: varios móviles, ranking en vivo, intervalo, acciones del administrador y retirada de una canción", async ({ browser, page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(90_000); // varios móviles y esperas de eventos en vivo
  const baseURL = info.project.use.baseURL as string;
  await login(page);
  const admin = page.request;

  // Escenario: biblioteca escaneada, temática con todo, sin autorrelleno y una canción sonando.
  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  const settings = await (await admin.get("/api/v1/admin/settings")).json();
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000, reserveLeadMs: 2000, trackRepeatMinutes: 0, artistRepeatCount: 0 } });
  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name: `Fiesta E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  expect((await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } })).ok()).toBe(true);
  await admin.post("/api/v1/admin/queue", { data: { trackId: await trackId(admin, "hips"), mode: "NOW", confirm: true } });

  const m1 = await phone(browser, baseURL, "192.168.1.31");
  const m2 = await phone(browser, baseURL, "192.168.1.32");
  const m3 = await phone(browser, baseURL, "192.168.1.33");
  await expect(m1.page.getByRole("region", { name: "Sonando ahora" })).toContainText("Hips Don't Lie");

  // El móvil 1 busca y vota.
  await m1.page.getByLabel("Buscar").fill("bohemian");
  await m1.page.getByRole("button", { name: "Votar Bohemian Rhapsody" }).click();
  await expect(m1.page.getByText("¡Voto registrado!")).toBeVisible();
  await expect(m1.page.getByRole("region", { name: "Cola" })).toContainText("Bohemian Rhapsody");
  await expect(m1.page.getByText(/Podrás votar de nuevo en (9|10):/)).toBeVisible();
  // Durante el intervalo ningún botón vota (y el servidor tampoco lo permitiría).
  await m1.page.getByLabel("Buscar").fill("dancing");
  await expect(m1.page.getByRole("button", { name: "Votar Dancing Queen" })).toBeDisabled();
  const again = await m1.request.post("/api/v1/votes", { data: { trackId: await trackId(admin, "dancing") } });
  expect(again.status()).toBe(429);
  expect((await again.json()).error.code).toBe("COOLDOWN_ACTIVE");
  expect(Number(again.headers()["retry-after"])).toBeGreaterThan(0);

  // El móvil 2 ve la canción ya en cola, vota lo mismo, y el móvil 1 ve el 2º voto SIN recargar.
  await m2.page.getByLabel("Buscar").fill("bohemian");
  await expect(m2.page.locator("ul.songs li", { hasText: "Bohemian Rhapsody" })).toContainText("En cola");
  await m2.page.getByRole("button", { name: "Votar Bohemian Rhapsody" }).click();
  await expect(m2.page.locator("ul.songs li", { hasText: "Bohemian Rhapsody" })).toContainText("Tu voto");
  await expect(m1.page.getByRole("region", { name: "Cola" })).toContainText("2 votos");

  // El móvil 3 vota otra: queda segunda.
  await m3.page.getByLabel("Buscar").fill("dancing");
  await m3.page.getByRole("button", { name: "Votar Dancing Queen" }).click();
  await expect(m3.page.getByRole("region", { name: "Cola" }).getByRole("listitem")).toHaveText([/Bohemian Rhapsody.*2 votos/, /Dancing Queen.*1 voto/]);

  // Administración: la cola ordenada, una manual con prioridad (marcada para el público) y saltar.
  await page.getByRole("button", { name: "Cola", exact: true }).click();
  const pending = page.getByRole("region", { name: "Pendientes" });
  await expect(pending.getByRole("listitem")).toHaveText([/Bohemian Rhapsody.*Voto.*2 votos/, /Dancing Queen.*Voto.*1 voto\s*$/]);
  await page.getByLabel("Buscar").fill("hijo de la luna");
  await page.getByRole("button", { name: "Con prioridad Hijo de la Luna" }).click();
  await expect(pending.getByRole("listitem").first()).toContainText("Hijo de la Luna");
  await expect(pending.getByRole("listitem").first()).toContainText("Manual");
  await expect(m2.page.getByRole("region", { name: "Cola" }).getByRole("listitem").first()).toContainText("Elegida por el local");

  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Saltar" }).click();
  await expect(m1.page.getByRole("region", { name: "Sonando ahora" })).toContainText("Hijo de la Luna"); // la manual con prioridad
  await expect(m1.page.getByRole("region", { name: "Cola" })).toContainText("Bohemian Rhapsody"); // sigue esperando su turno

  // Retirada: se bloquea una votada → su voto se anula y el móvil 3 recupera el derecho a votar.
  await expect(m3.page.getByText(/Podrás votar de nuevo/)).toBeVisible();
  const dancing = await trackId(admin, "dancing");
  expect((await admin.patch(`/api/v1/admin/tracks/${dancing}`, { data: { blocked: true, blockReason: "e2e" } })).ok()).toBe(true);
  await expect(m3.page.getByText("Puedes votar ya.")).toBeVisible();
  await expect(m3.page.getByRole("region", { name: "Cola" })).not.toContainText("Dancing Queen");
  await m3.page.getByLabel("Buscar").fill("dancing");
  await expect(m3.page.getByRole("button", { name: "Votar Dancing Queen" })).toHaveCount(0); // bloqueada: ya no es del catálogo

  // Los votos se acumulan: sin intervalo, la misma persona puede votar otra vez la misma canción y suma (no se sustituye).
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 0, reserveLeadMs: 2000, trackRepeatMinutes: 0, artistRepeatCount: 0 } });
  await m2.page.getByLabel("Buscar").fill("bohemian");
  const row = m2.page.locator("ul.songs li", { hasText: "Bohemian Rhapsody" });
  await expect(row.getByRole("button", { name: "Votar Bohemian Rhapsody" })).toBeEnabled(); // «Tu voto» ya no bloquea
  await row.getByRole("button", { name: "Votar Bohemian Rhapsody" }).click();
  await expect(row).toContainText("Tus 2 votos");
  await expect(m1.page.getByRole("region", { name: "Cola" })).toContainText("3 votos"); // m1 + los dos de m2

  for (const m of [m1, m2, m3]) await m.context.close();
  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
});
