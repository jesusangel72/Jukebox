import { expect, test, type Page } from "@playwright/test";
import { crc32, deflateSync } from "node:zlib";

const PASSWORD = "contraseña-de-pruebas";

/** PNG gris de w×h píxeles: dos tamaños distintos permiten saber cuál de las dos portadas se está viendo. */
function png(w: number, h: number) {
  const chunk = (type: string, data: Buffer) => {
    const body = Buffer.concat([Buffer.from(type), data]);
    const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
    const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body));
    return Buffer.concat([len, body, crc]);
  };
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; // 8 bits, escala de grises
  const rows = Buffer.alloc((w + 1) * h, 0x80); for (let y = 0; y < h; y++) rows[y * (w + 1)] = 0; // filtro 0 por fila
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), chunk("IHDR", ihdr), chunk("IDAT", deflateSync(rows)), chunk("IEND", Buffer.alloc(0))]);
}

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

test("portada manual: al cerrar y reabrir la pista se ve la última subida, no la anterior", async ({ page }, info) => {
  test.skip(info.project.name !== "escritorio", "flujo con estado compartido");
  await login(page);
  await page.request.post("/api/v1/admin/library/scan", { data: {} });
  await expect.poll(async () => (await (await page.request.get("/api/v1/admin/library/scan")).json()).state).not.toBe("RUNNING");
  await page.getByRole("button", { name: "Discoteca" }).click();
  await page.getByLabel("Buscar").fill("bohemian");
  const edit = () => page.getByRole("row", { name: /Bohemian Rhapsody/ }).getByRole("button", { name: "Editar" });
  const panel = page.getByRole("complementary", { name: /Editar Bohemian/ });
  const width = () => panel.getByRole("img", { name: /Portada/ }).evaluate((i: HTMLImageElement) => (i.complete ? i.naturalWidth : 0));

  await edit().click();
  // Hay dos «Subir imagen» (álbum y solo esta pista): esta prueba sube la del álbum, la primera.
  await panel.getByLabel(/Subir imagen/).first().setInputFiles({ name: "a.png", mimeType: "image/png", buffer: png(3, 3) });
  await expect(panel.getByText("Portada guardada")).toBeVisible();
  await expect.poll(width).toBe(3);
  await panel.getByRole("button", { name: "Cerrar" }).click();

  await edit().click(); // la 3×3 ya está cargada en la página
  await expect.poll(width).toBe(3);
  await panel.getByLabel(/Subir imagen/).first().setInputFiles({ name: "b.png", mimeType: "image/png", buffer: png(5, 5) });
  await expect(panel.getByText("Portada guardada")).toBeVisible();
  await expect.poll(width).toBe(5);
  await panel.getByRole("button", { name: "Guardar" }).click();
  await panel.getByRole("button", { name: "Cerrar" }).click();

  await edit().click();
  await expect.poll(width).toBe(5); // antes salía la 3×3 de la memoria del navegador
});
