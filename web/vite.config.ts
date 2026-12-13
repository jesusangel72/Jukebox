import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// En desarrollo, /api se proxifica al dev-server (o al teléfono) para no duplicar lógica.
export default defineConfig({
  plugins: [react()],
  server: { proxy: { "/api": process.env.JUKEBOX_URL ?? "http://localhost:8080" } },
  build: { outDir: "dist", sourcemap: false },
});
