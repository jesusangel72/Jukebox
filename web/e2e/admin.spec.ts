import { expect, test } from "@playwright/test";

const PASSWORD = "contraseña-de-pruebas";

// Un solo flujo secuencial: alta → panel → cierre → login. Se ejecuta una vez (proyecto escritorio) porque la BD es compartida.
test("alta, panel en vivo, logout y login de administrador", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await page.goto("/admin");

  await page.getByRole("button", { name: "Primera vez / restablecer" }).click();
  await page.getByLabel(/Código de alta/).fill("00000000");
  await page.getByLabel(/^Contraseña/).fill(PASSWORD);
  await page.getByRole("button", { name: "Crear y entrar" }).click();
  await expect(page.getByRole("alert")).toHaveText("Código de alta incorrecto");

  await page.getByLabel(/Código de alta/).fill("12345678");
  await page.getByRole("button", { name: "Crear y entrar" }).click();
  await expect(page.getByRole("region", { name: "Estado del servidor" })).toBeVisible();
  await expect(page.getByRole("status", { name: "Canal en vivo" })).toHaveText("conectado");
  await expect(page.getByRole("cell", { name: "Contraseña de administrador creada" })).toBeVisible();

  await page.getByRole("button", { name: "Cerrar sesión" }).click();
  await expect(page.getByRole("form", { name: "Iniciar sesión" })).toBeVisible();

  await page.getByLabel(/^Contraseña/).fill("incorrecta-incorrecta");
  await page.getByRole("button", { name: "Entrar" }).click();
  await expect(page.getByRole("alert")).toHaveText("Contraseña incorrecta");

  await page.getByLabel(/^Contraseña/).fill(PASSWORD);
  await page.getByRole("button", { name: "Entrar" }).click();
  await expect(page.getByRole("region", { name: "Estado del servidor" })).toBeVisible();
});
