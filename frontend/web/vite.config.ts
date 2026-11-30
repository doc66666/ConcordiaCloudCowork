import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Only a local development proxy. Production must provide its own same-origin /api reverse proxy.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      "/api/v1/chat": {
        target: process.env.CHAT_TARGET ?? "http://127.0.0.1:8092",
        changeOrigin: true,
      },
      "/api": {
        target: process.env.API_TARGET ?? "http://127.0.0.1:8080",
        changeOrigin: true,
      },
    },
  },
});
