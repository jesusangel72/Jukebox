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

test("temáticas: vista previa, inclusión/exclusión manual, activar, cambios sin aplicar y terminar la sesión", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await login(page);

  // La biblioteca de prueba (8 WAV) puede no estar indexada si este fichero se ejecuta solo.
  await page.getByRole("button", { name: "Discoteca" }).click();
  await page.getByRole("button", { name: "Escanear discoteca" }).click();
  await expect(page.getByRole("status", { name: "Estado del escaneo" })).toContainText("Escaneo terminado");

  await page.getByRole("button", { name: "Temáticas", exact: true }).click();
  await expect(page.getByRole("status", { name: "Sesión en marcha" })).toContainText("No hay ninguna sesión en marcha");
  // Las plantillas de la primera ejecución existen.
  for (const n of ["Años 80", "Pop de los 90", "Rock clásico", "Fiesta latina", "Selección personalizada"]) {
    await expect(page.getByRole("row", { name: new RegExp(n) })).toBeVisible();
  }

  // Años 80 = etiqueta 1980s → Hijo de la Luna (1986) y La Bamba (1987).
  await page.getByRole("button", { name: "Abrir Años 80" }).click();
  const summary = page.getByRole("status", { name: "Resumen de la vista previa" });
  await expect(summary).toContainText("2 canciones votables");
  await expect(page.getByText("Solo hay 2 canciones votables")).toBeVisible(); // aviso de catálogo pequeño, no bloquea

  // Inclusión manual de una de 1975 que no cumple la regla.
  await page.getByLabel("Buscar en la discoteca").fill("bohemian");
  await page.getByRole("button", { name: "Incluir Bohemian Rhapsody" }).click();
  await expect(summary).toContainText("3 canciones votables");
  await expect(summary).toContainText("1 añadidas a mano");
  await expect(page.getByRole("region", { name: "Vista previa del catálogo" }).getByRole("row", { name: /Bohemian Rhapsody/ })).toContainText("A mano");

  // Exclusión manual de una que sí cumple.
  await page.getByRole("button", { name: "Excluir Hijo de la Luna", exact: true }).last().click();
  await expect(summary).toContainText("2 canciones votables");
  await page.getByRole("button", { name: /Excluidas a mano \(1\)/ }).click();
  await expect(page.getByRole("row", { name: /Hijo de la Luna/ }).last()).toBeVisible();
  await page.getByRole("button", { name: /Votables \(2\)/ }).click();

  // Activar con confirmación.
  await page.getByRole("button", { name: "Revisar y activar…" }).click();
  const dialog = page.getByRole("dialog", { name: "Confirmar activación" });
  await expect(dialog).toContainText("2 canciones votables");
  await dialog.getByRole("button", { name: "Activar ahora" }).click();
  await expect(dialog).toBeHidden();
  await expect(page.getByRole("heading", { name: /Años 80/ })).toContainText("En marcha");

  // Cambio con la sesión en marcha, sin aplicarlo al instante: queda como “cambios sin aplicar”.
  await page.getByLabel(/Aplicar las exclusiones/).uncheck();
  await page.getByRole("button", { name: "Excluir La Bamba", exact: true }).last().click();
  await expect(summary).toContainText("1 canciones votables"); // la vista previa de la temática ya lo refleja
  await page.getByRole("button", { name: "← Volver a las temáticas" }).click();
  const session = page.getByRole("status", { name: "Sesión en marcha" });
  await expect(session).toContainText("En marcha: Años 80");
  await expect(session).toContainText("2 canciones votables"); // …pero la sesión no cambió
  const pending = page.getByRole("region", { name: "Cambios sin aplicar" });
  await expect(pending).toContainText("saldrían 1");
  await pending.getByRole("button", { name: "Revisar" }).click();
  await expect(pending).toContainText("La Bamba");
  await pending.getByRole("button", { name: "Aplicar a la sesión" }).click();
  await expect(session).toContainText("1 canciones votables");
  await expect(pending).toBeHidden();

  // Un cliente público ve el nombre de la fiesta en directo.
  const client = await page.context().newPage();
  await client.goto("/");
  await expect(client.getByRole("region", { name: "Fiesta actual" })).toContainText("Años 80");

  // Una temática vacía no se puede activar.
  await page.getByLabel("Nueva temática").fill("Vacía E2E");
  await page.getByRole("button", { name: "Crear", exact: true }).click();
  await page.getByRole("button", { name: "Revisar y activar…" }).click();
  const empty = page.getByRole("dialog", { name: "Confirmar activación" });
  await expect(empty.getByRole("alert")).toContainText("catálogo está vacío");
  await expect(empty.getByRole("button", { name: "Activar ahora" })).toBeDisabled();
  await empty.getByRole("button", { name: "Cancelar" }).click();
  await page.getByRole("button", { name: "← Volver a las temáticas" }).click();

  // Terminar la sesión: el cliente pasa a “sin fiesta” sin recargar.
  page.once("dialog", (d) => d.accept());
  await page.getByRole("button", { name: "Terminar sesión" }).click();
  await expect(session).toContainText("No hay ninguna sesión en marcha");
  await expect(client.getByRole("region", { name: "Fiesta actual" })).toContainText("no hay ninguna fiesta activa");

  // Historial conservado.
  await page.getByRole("button", { name: "Historial de sesiones" }).click();
  await expect(page.getByRole("row", { name: /Años 80/ })).toContainText("Terminada a mano");
});
