import path from "node:path";
import { defineConfig, devices } from "@playwright/test";

const port = 8081;

// Arranca el dev-server de :core (Ktor + SQLite reales, sin audio) sirviendo web/dist.
export default defineConfig({
  testDir: "e2e",
  globalSetup: "./e2e/global-setup.ts",
  workers: 1, // el servidor y su base de datos son compartidos: los tests se ejecutan en serie
  webServer: {
    command: String.raw`.\gradlew.bat :dev-server:run --no-daemon -q`,
    cwd: "../android",
    url: `http://localhost:${port}/api/v1/health`,
    timeout: 180_000,
    reuseExistingServer: !process.env.CI,
    env: {
      JUKEBOX_PORT: String(port),
      JUKEBOX_WEB_DIST: "../../web/dist",
      JUKEBOX_DB: "build/e2e.db",
      JUKEBOX_RESET_DB: "1",
      JUKEBOX_MUSIC_DIR: path.resolve("e2e/.music"),
      JUKEBOX_DEV_SETUP_CODE: "12345678",
      JUKEBOX_DEV_IP_HEADER: "1", // varios “móviles” desde un PC: cada contexto manda su IP en X-Dev-Client-Ip
      JUKEBOX_SIMULATE_PLAYER: "1", // reproductor simulado (sin audio) con canciones de 60 s
      JUKEBOX_SIM_TRACK_MS: "60000",
      JAVA_HOME: process.env.JAVA_HOME ?? "C:\Program Files\Android\Android Studio\jbr",
    },
  },
  use: { baseURL: `http://localhost:${port}` },
  projects: [
    { name: "movil", use: { ...devices["Pixel 7"] } },
    { name: "escritorio", use: { ...devices["Desktop Chrome"] } },
  ],
});
