import AxeBuilder from "@axe-core/playwright";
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

test("web pública: sin fiesta, filtros por etiqueta, progreso, accesibilidad y móvil estrecho", async ({ browser, page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(90_000);
  await login(page);
  const admin = page.request;
  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  const settings = await (await admin.get("/api/v1/admin/settings")).json();
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000 } });
  await admin.post("/api/v1/admin/sessions/end", { data: {} }); // por si otro test dejó una fiesta

  const viewer = await browser.newContext({ baseURL: info.project.use.baseURL as string, extraHTTPHeaders: { "X-Dev-Client-Ip": "192.168.1.51" } });
  const user = await viewer.newPage();
  await user.goto("/");
  await expect(user.getByText("Ahora mismo no hay ninguna fiesta activa.")).toBeVisible();
  expect((await user.request.get("/api/v1/tags")).status()).toBe(409); // SESSION_INACTIVE

  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name: `Pública E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  expect((await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } })).ok()).toBe(true);
  const id = (await (await admin.get("/api/v1/admin/tracks?q=hips")).json()).items[0].id;
  await admin.post("/api/v1/admin/queue", { data: { trackId: id, mode: "NOW", confirm: true } });

  // La fiesta aparece sin recargar; la canción que suena lleva barra de progreso.
  const now = user.getByRole("region", { name: "Sonando ahora" });
  await expect(now).toContainText("Hips Don't Lie");
  await expect(now.getByRole("progressbar", { name: "Progreso de la canción" })).toBeVisible();

  // Filtros: década (OR dentro de la categoría), combinados con el buscador (AND), y quitar filtros.
  const songs = user.getByRole("region", { name: "Canciones" });
  await songs.getByText("Filtros").click();
  await expect(songs.getByText("8 canciones")).toBeVisible();
  await songs.getByRole("button", { name: /^1970s/ }).click();
  await expect(songs.getByRole("button", { name: /^1970s/ })).toHaveAttribute("aria-pressed", "true");
  await expect(songs.getByText("2 canciones")).toBeVisible();
  await expect(songs.locator("ul.songs li")).toHaveCount(2);
  await songs.getByRole("button", { name: /^1980s/ }).click();
  await expect(songs.getByText("4 canciones")).toBeVisible();
  await songs.getByLabel("Buscar").fill("bohemian");
  await expect(songs.getByText("1 canción")).toBeVisible();
  await songs.getByLabel("Buscar").fill("");
  await songs.getByRole("button", { name: "Quitar filtros" }).click();
  await expect(songs.getByText("8 canciones")).toBeVisible();

  // Sin haber votado nunca no hay nada que anunciar (regresión: un reloj desfasado 1 s lo anunciaba al cargar).
  await expect(user.getByText("Ya puedes votar de nuevo.")).toHaveCount(0);

  // Accesibilidad automática (WCAG A/AA) con fiesta activa y filtros abiertos.
  const results = await new AxeBuilder({ page: user }).withTags(["wcag2a", "wcag2aa"]).analyze();
  expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target).join(" ")}`)).toEqual([]);

  // Móvil estrecho: sin desplazamiento horizontal.
  await user.setViewportSize({ width: 320, height: 640 });
  expect(await user.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);

  await viewer.close();
  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
});
