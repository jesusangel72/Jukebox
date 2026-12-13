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

const TABS = ["Panel", "Discoteca", "Etiquetas", "Temáticas", "Cola", "Configuración"];

/** Accesibilidad WCAG A/AA y ausencia de desplazamiento horizontal en cada pestaña, en escritorio y en un móvil estrecho. */
test("administración: axe y móvil estrecho en todas las pestañas", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(120_000);
  await login(page);
  const admin = page.request;

  // Estado con contenido: biblioteca, temática activa y cola con una canción manual.
  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  await admin.post("/api/v1/admin/sessions/end", { data: {} });
  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name: `A11y E2E ${Date.now()}`, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } });
  const id = (await (await admin.get("/api/v1/admin/tracks?q=bohemian")).json()).items[0].id;
  await admin.post("/api/v1/admin/queue", { data: { trackId: id, mode: "END" } });

  const scan = async (label: string) => {
    const results = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa"]).analyze();
    expect(results.violations.map((v) => `${label} ${v.id}: ${v.nodes.map((n) => n.target).join(" ")}`)).toEqual([]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `${label}: desplazamiento horizontal`).toBe(true);
  };

  for (const size of [{ width: 1280, height: 800 }, { width: 360, height: 740 }]) {
    await page.setViewportSize(size);
    for (const tab of TABS) {
      const button = page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: tab, exact: true });
      await button.click();
      await expect(button).toHaveAttribute("aria-current", "page");
      await page.waitForTimeout(400); // deja terminar las cargas de la pestaña
      await scan(`${tab} @${size.width}`);
    }
  }

  // Paneles superpuestos: editar una pista y editor de temática.
  for (const size of [{ width: 1280, height: 800 }, { width: 360, height: 740 }]) {
    await page.setViewportSize(size);
    await page.getByRole("button", { name: "Discoteca", exact: true }).click();
    await page.getByRole("row", { name: /Bohemian/ }).getByRole("button", { name: "Editar" }).click();
    await expect(page.getByRole("complementary", { name: /Editar Bohemian/ })).toBeVisible();
    await scan(`editar pista @${size.width}`);
    await page.getByRole("button", { name: "Cerrar", exact: true }).click();
  }

  // Editor de temática (con vista previa del catálogo) y el historial de sesiones.
  for (const size of [{ width: 1280, height: 800 }, { width: 360, height: 740 }]) {
    await page.setViewportSize(size);
    const nav = page.getByRole("navigation", { name: "Secciones de administración" });
    await nav.getByRole("button", { name: "Temáticas", exact: true }).click();
    await page.getByRole("navigation", { name: "Vista de temáticas" }).getByRole("button", { name: "Temáticas", exact: true }).click(); // la vista se recuerda
    await page.getByRole("button", { name: /^Abrir / }).first().click();
    await page.waitForTimeout(600);
    await scan(`editor de temática @${size.width}`);
    await nav.getByRole("button", { name: "Panel", exact: true }).click();
    await nav.getByRole("button", { name: "Temáticas", exact: true }).click();
    await page.getByRole("navigation", { name: "Vista de temáticas" }).getByRole("button", { name: "Historial de sesiones" }).click();
    await page.waitForTimeout(400);
    await scan(`historial de sesiones @${size.width}`);
  }

  await page.setViewportSize({ width: 1280, height: 800 });
  await page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: "Temáticas", exact: true }).click();
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
});

test("panel: reproductor, fiesta, cola, biblioteca y auditoría legible; configuración persiste; sesión caducada vuelve al login", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  test.setTimeout(90_000);
  await login(page);
  const admin = page.request;
  await admin.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await admin.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  const settings = await (await admin.get("/api/v1/admin/settings")).json();
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000 } });
  await admin.post("/api/v1/admin/sessions/end", { data: {} });
  const name = `Panel E2E ${Date.now()}`;
  const theme = await (await admin.post("/api/v1/admin/themes", { data: { name, rules: [{ mode: "INCLUDE", type: "ALL_LIBRARY" }] } })).json();
  const hash = (await (await admin.get(`/api/v1/admin/themes/${theme.id}/preview?pageSize=1`)).json()).previewHash;
  await admin.post("/api/v1/admin/sessions/activate", { data: { themeId: theme.id, previewHash: hash } });
  const id = async (q: string) => (await (await admin.get(`/api/v1/admin/tracks?q=${q}`)).json()).items[0].id as number;
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("hips"), mode: "NOW", confirm: true } });
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("bohemian"), mode: "END" } });
  await admin.post("/api/v1/admin/queue", { data: { trackId: await id("dancing"), mode: "END" } });

  await page.goto("/admin");
  const player = page.getByRole("region", { name: "Reproductor" });
  await expect(player.getByRole("status")).toContainText("Hips Don't Lie");
  await expect(page.getByRole("region", { name: "Fiesta" })).toContainText(name);
  await expect(page.getByRole("region", { name: "Cola" })).toContainText("Dancing Queen");
  await expect(page.getByRole("region", { name: "Discoteca" })).toContainText("disponibles");

  // Controles del reproductor desde el panel, y «Saltar» solo aquí (en la Cola ya hay uno junto a la canción).
  await player.getByRole("button", { name: "Pausar" }).click();
  await expect(player.getByRole("status")).toContainText("En pausa");
  await player.getByRole("button", { name: "Reanudar" }).click();
  await expect(player.getByRole("status")).toContainText("Sonando");
  page.once("dialog", (d) => d.accept());
  await player.getByRole("button", { name: "Saltar" }).click();
  await expect(player.getByRole("status")).toContainText(/Bohemian|Dancing/);

  // Los cambios de la sesión sin aplicar salen en la tarjeta «Fiesta».
  await admin.put(`/api/v1/admin/themes/${theme.id}/overrides/${await id("hips")}`, { data: { action: "EXCLUDE" } });
  await admin.put(`/api/v1/admin/themes/${theme.id}/overrides/${await id("dancing")}?apply=false`, { data: { action: "EXCLUDE" } });
  await expect(page.getByRole("region", { name: "Fiesta" })).toContainText("Cambios sin aplicar");
  await page.getByRole("region", { name: "Fiesta" }).getByRole("link", { name: "Gestionar temáticas" }).click();
  await expect(page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: "Temáticas", exact: true })).toHaveAttribute("aria-current", "page");
  await page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: "Panel", exact: true }).click();

  // Auditoría: acciones con nombre legible y paginada.
  const audit = page.getByRole("region", { name: "Registro de auditoría" });
  await expect(audit.getByRole("cell", { name: "Fiesta iniciada" }).first()).toBeVisible();
  await expect(audit.getByText(/Página 1 de \d+/)).toBeVisible();
  await audit.getByRole("button", { name: "Más antiguas" }).click();
  await expect(audit.getByText(/Página 2 de/)).toBeVisible();

  // Configuración: se guarda y se conserva al recargar.
  const nav = page.getByRole("navigation", { name: "Secciones de administración" });
  await nav.getByRole("button", { name: "Configuración", exact: true }).click();
  await page.getByLabel(/Máximo de canciones votadas pendientes/).fill("17");
  await page.getByRole("button", { name: "Guardar" }).click();
  await expect(page.getByRole("status", { name: "Guardado" })).toBeVisible();
  await page.reload();
  await page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: "Configuración", exact: true }).click();
  await expect(page.getByLabel(/Máximo de canciones votadas pendientes/)).toHaveValue("17");
  expect((await (await admin.get("/api/v1/admin/settings")).json()).maxPendingTracks).toBe(17);
  await admin.put("/api/v1/admin/settings", { data: { ...settings, autofill: false, voteIntervalMs: 600000 } });

  // Sesión caducada: la siguiente llamada de administración devuelve al inicio de sesión.
  await page.context().clearCookies();
  await page.getByRole("navigation", { name: "Secciones de administración" }).getByRole("button", { name: "Cola", exact: true }).click();
  await expect(page.getByRole("form", { name: "Iniciar sesión" })).toBeVisible();
});

