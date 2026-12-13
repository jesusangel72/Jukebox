import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";

const PASSWORD = "contraseña-de-pruebas";
// PNG de 1×1 píxel: imagen real que el navegador decodifica (si no, onError la ocultaría).
const PNG = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==", "base64");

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

/** La imagen se ha descargado y decodificado (no es el marcador ni un icono roto). */
const loaded = (img: import("@playwright/test").Locator) =>
  expect.poll(() => img.evaluate((i: HTMLImageElement) => i.complete && i.naturalWidth > 0)).toBe(true);

test("pantalla Próximas Canciones y portadas: subir desde administración, verlas en vivo, quitar", async ({ browser, page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(90_000);
  await login(page);
  const admin = page.request;
  const id = async (q: string) => (await (await admin.get(`/api/v1/admin/tracks?q=${encodeURIComponent(q)}`)).json()).items[0].id as number;

  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  const settings = await (await admin.get("/api/v1/admin/settings")).json();
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000, reserveLeadMs: 120000, trackRepeatMinutes: 0, artistRepeatCount: 0 } });
  await admin.post("/api/v1/admin/sessions/end", { data: {} });
  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name: `Pantalla E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  expect((await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } })).ok()).toBe(true);
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("hips"), mode: "NOW", confirm: true } });
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("bohemian"), mode: "END" } });
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("dancing"), mode: "END" } });

  // Pantalla del local: solo lo que suena y la cola, sin nada que pulsar.
  const tv = await browser.newContext({ baseURL: info.project.use.baseURL as string, viewport: { width: 1920, height: 1080 } });
  const screen = await tv.newPage();
  await screen.goto("/proximas");
  await expect(screen.getByRole("heading", { name: "Próximas Canciones", level: 1 })).toBeAttached(); // solo para lectores de pantalla
  await expect(screen.getByRole("heading", { name: "Próximas", level: 2, exact: true })).toBeVisible();
  await expect(screen.getByText("Pantalla E2E")).toHaveCount(0); // sin el nombre de la temática
  await expect(screen).toHaveTitle("Próximas Canciones");
  const now = screen.getByRole("region", { name: "Sonando ahora" });
  const next = screen.getByRole("region", { name: "Próximas canciones" });
  await expect(now).toContainText("Hips Don't Lie");
  await expect.poll(async () => (await (await screen.request.get("/api/v1/queue")).json()).next?.track.title).toBe("Bohemian Rhapsody"); // reservada
  await expect(next.getByRole("listitem")).toHaveText([/Bohemian Rhapsody/, /Dancing Queen/]); // la reservada es la nº 1
  await expect(screen.getByRole("button")).toHaveCount(0);
  await expect(screen.getByRole("textbox")).toHaveCount(0);
  await expect(now.locator("img")).toHaveCount(0); // sin portada todavía: marcador, no imagen rota

  // Asignar la portada del álbum desde administración: aparece en la pantalla y en la web de votación SIN recargar.
  const phone = await browser.newContext({ baseURL: info.project.use.baseURL as string, extraHTTPHeaders: { "X-Dev-Client-Ip": "192.168.1.61" } });
  const user = await phone.newPage();
  await user.goto("/");
  await expect(user.getByRole("region", { name: "Sonando ahora" })).toContainText("Hips Don't Lie");
  const up = await admin.put(`/api/v1/admin/tracks/${await id("hips")}/cover`, { data: PNG, headers: { "Content-Type": "image/png" } });
  expect(up.status(), await up.text()).toBe(204);
  await loaded(now.getByRole("img", { name: /Portada/ }));
  await loaded(user.getByRole("region", { name: "Sonando ahora" }).getByRole("img", { name: /Portada/ }));

  // Y la de una canción de la cola, desde la interfaz de administración (biblioteca → editar → subir).
  await page.getByRole("button", { name: "Discoteca" }).click();
  await page.getByLabel("Buscar").fill("bohemian");
  await page.getByRole("row", { name: /Bohemian Rhapsody/ }).getByRole("button", { name: "Editar" }).click();
  const panel = page.getByRole("complementary", { name: /Editar Bohemian/ });
  // Hay dos «Subir imagen» (álbum y solo esta pista): se sube la del álbum, la primera.
  await panel.getByLabel(/Subir imagen/).first().setInputFiles({ name: "cover.png", mimeType: "image/png", buffer: PNG });
  await expect(panel.getByText("Portada guardada")).toBeVisible();
  await loaded(next.getByRole("listitem").first().getByRole("img", { name: /Portada/ }));
  await panel.getByLabel(/Subir imagen/).first().setInputFiles({ name: "malo.png", mimeType: "image/png", buffer: Buffer.from("no soy una imagen") });
  await expect(panel.getByRole("alert")).toContainText("Formato de imagen no válido");

  // Pausa → la pantalla lo dice; accesibilidad automática de la pantalla.
  await admin.post("/api/v1/admin/playback/pause");
  await expect(now).toContainText("En pausa");
  const results = await new AxeBuilder({ page: screen }).withTags(["wcag2a", "wcag2aa"]).analyze();
  expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target).join(" ")}`)).toEqual([]);

  // Quitar la portada: vuelve el marcador, también en vivo.
  expect((await admin.delete(`/api/v1/admin/tracks/${await id("hips")}/cover`)).status()).toBe(204);
  await expect(now.locator("img")).toHaveCount(0);
  expect((await tv.request.get(`/api/v1/cover/${await id("hips")}`)).status()).toBe(404);

  await admin.post("/api/v1/admin/playback/resume");

  // Sin votos ni entradas manuales: al menos 5 «Aleatoria» por adelantado (y desaparecen cuando hay otras).
  for (const q of ["bohemian", "dancing"]) {
    const st = (await (await admin.get("/api/v1/admin/queue")).json()).state;
    const e = [st.next, ...st.pending].find((p) => p?.track.title.toLowerCase().includes(q));
    await admin.delete(`/api/v1/admin/queue/${e.entryId}`);
  }
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: true, voteIntervalMs: 600000, trackRepeatMinutes: 0, artistRepeatCount: 0 } });
  await expect(next.getByRole("listitem")).toHaveCount(5);
  await expect(next.getByText("Aleatoria")).toHaveCount(5);
  await expect(next.getByText(/voto/)).toHaveCount(0);
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000 } });
  await tv.close();
  await phone.close();
  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
});
