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

test("reproductor: suena lo pedido, pausa, reanuda, detiene y el público lo ve", async ({ browser, page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(60_000);
  await login(page);
  const admin = page.request;

  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  const settings = await (await admin.get("/api/v1/admin/settings")).json();
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false } });
  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name: `Reproductor E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  expect((await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } })).ok()).toBe(true);

  const viewer = await browser.newContext({ baseURL: info.project.use.baseURL as string });
  const user = await viewer.newPage();
  await user.goto("/");

  const id = (await (await admin.get("/api/v1/admin/tracks?q=hips")).json()).items[0].id;
  await admin.post("/api/v1/admin/queue", { data: { trackId: id, mode: "NOW", confirm: true } });

  await page.getByRole("button", { name: "Cola", exact: true }).click();
  const player = page.getByRole("region", { name: "Reproductor" });
  await expect(player.getByRole("status")).toContainText("Sonando");
  await expect(player.getByRole("status")).toContainText("Hips Don't Lie");
  await expect(user.getByRole("region", { name: "Sonando ahora" })).toContainText("Hips Don't Lie");

  await player.getByRole("button", { name: "Pausar" }).click();
  await expect(player.getByRole("status")).toContainText("En pausa");
  expect((await (await user.request.get("/api/v1/playback")).json()).status).toBe("PAUSED");
  await player.getByRole("button", { name: "Reanudar" }).click();
  await expect(player.getByRole("status")).toContainText("Sonando");

  page.once("dialog", (d) => d.accept());
  await player.getByRole("button", { name: "Detener" }).click();
  await expect(player.getByRole("status")).toContainText("Detenido");
  await expect(user.getByRole("region", { name: "Sonando ahora" })).toContainText("Nada sonando");

  await viewer.close();
  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
});
