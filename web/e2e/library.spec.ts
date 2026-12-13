import { expect, test, type Page } from "@playwright/test";

const PASSWORD = "contraseña-de-pruebas";

async function login(page: Page) {
  await page.goto("/admin");
  await page.getByLabel(/^Contraseña/).fill(PASSWORD);
  await page.getByRole("button", { name: "Entrar" }).click();
  // Si nadie ha creado todavía la contraseña (este fichero ejecutado solo), se hace el alta.
  const nav = page.getByRole("navigation", { name: "Secciones de administración" });
  if (!(await nav.isVisible({ timeout: 1500 }).catch(() => false))) {
    await page.getByRole("button", { name: "Primera vez / restablecer" }).click();
    await page.getByLabel(/Código de alta/).fill("12345678");
    await page.getByLabel(/^Contraseña/).fill(PASSWORD);
    await page.getByRole("button", { name: "Crear y entrar" }).click();
  }
  await expect(nav).toBeVisible();
}

test("biblioteca: escanear, buscar, etiquetar en lote, editar una pista y conservar todo al reescanear", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await login(page);
  await page.getByRole("button", { name: "Discoteca" }).click();

  // Escaneo de la carpeta de prueba (8 archivos WAV).
  await page.getByRole("button", { name: "Escanear discoteca" }).click();
  const scan = page.getByRole("status", { name: "Estado del escaneo" });
  await expect(scan).toContainText("Escaneo terminado");
  await expect(scan).toContainText("nuevas 8");
  await expect(page.getByRole("row")).toHaveCount(9); // cabecera + 8
  await expect(page.getByRole("row", { name: /Bohemian Rhapsody/ })).toContainText("1970s");

  // Búsqueda sin acentos.
  await page.getByLabel("Buscar").fill("exito");
  await expect(page.getByRole("row")).toHaveCount(2);
  await expect(page.getByRole("row", { name: /Éxito/ })).toBeVisible();
  await page.getByLabel("Buscar").fill("");
  await expect(page.getByRole("row")).toHaveCount(9);

  // Etiquetado en lote de toda la página.
  await page.getByLabel("Seleccionar la página").check();
  const batch = page.getByRole("region", { name: "Acciones en lote" });
  await batch.getByRole("combobox").selectOption({ label: "Baile (0)" });
  await batch.getByRole("button", { name: "Añadir etiqueta" }).click();
  await expect(page.getByRole("status", { name: "Aviso" })).toHaveText("Etiqueta añadida en 8 pistas");

  // Filtro por etiqueta (Baile) + por década (1990s): categorías distintas → AND.
  await page.getByLabel("Filtrar por etiqueta").selectOption({ label: "Baile (8)" });
  await expect(page.getByRole("row")).toHaveCount(9);
  await page.getByLabel("Filtrar por etiqueta").selectOption({ label: "1990s (3)" });
  await expect(page.getByRole("row")).toHaveCount(4); // Soda Stereo, Nirvana, Diva

  // Edición: año manual.
  await page.getByRole("row", { name: /Éxito/ }).getByRole("button", { name: "Editar" }).click();
  const panel = page.getByRole("complementary", { name: /Editar/ });
  await panel.getByLabel(/Año manual/).fill("2001");
  await panel.getByRole("button", { name: "Guardar" }).click();
  await panel.getByRole("button", { name: "Cerrar" }).click();
  await expect(page.getByRole("row", { name: /Éxito/ })).toContainText("2001");

  // Reescanear no cambia nada ni pierde etiquetas.
  await page.getByRole("button", { name: "Escanear discoteca" }).click();
  await expect(scan).toContainText("nuevas 0");
  await expect(page.getByRole("row", { name: /Éxito/ })).toContainText("2001");
  await expect(page.getByRole("row", { name: /Éxito/ })).toContainText("Baile");
});

test("etiquetas: crear, rechazar duplicados por mayúsculas/acentos, desactivar", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await login(page);
  await page.getByRole("button", { name: "Etiquetas" }).click();

  const form = page.getByRole("form", { name: "Crear etiqueta" });
  await form.getByLabel("Nombre").fill("Romántica");
  await form.getByLabel("Categoría").selectOption("MOOD");
  await form.getByRole("button", { name: "Crear" }).click();
  await expect(page.getByRole("region", { name: "Ambiente" })).toContainText("Romántica");

  await form.getByLabel("Nombre").fill("  ROMANTICA ");
  await form.getByLabel("Categoría").selectOption("MOOD");
  await form.getByRole("button", { name: "Crear" }).click();
  await expect(page.getByRole("alert")).toContainText("Ya existe una etiqueta");

  const row = page.getByRole("row", { name: /Romántica/ });
  await row.getByRole("button", { name: "Desactivar" }).click();
  await expect(page.getByRole("row", { name: /Romántica/ }).getByRole("button", { name: "Activar" })).toBeVisible();
});
