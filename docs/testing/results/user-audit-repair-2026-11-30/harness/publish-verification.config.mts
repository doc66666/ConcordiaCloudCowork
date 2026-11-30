import { defineConfig } from "vite";
import base from "./vite.config";
// Verification only: shared node_modules lives outside this temporary worktree.
export default defineConfig({ ...base, server: { ...base.server, fs: { allow: [process.cwd(), "D:/ConcordiaCloudCowork/frontend/web/node_modules"] } } });
