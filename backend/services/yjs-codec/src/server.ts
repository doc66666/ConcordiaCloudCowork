import { createServer } from "node:http";
import { timingSafeEqual } from "node:crypto";
import { CodecPool } from "./pool.js";

const token = process.env.CODEC_TOKEN;
if (!token) throw new Error("CODEC_TOKEN is required");
let active = 0;
const pool = new CodecPool();
const server = createServer(async (req, res) => {
  const reply = (status: number, data: unknown) => {
    if (!res.destroyed) { res.writeHead(status, { "content-type": "application/json" }); res.end(JSON.stringify(data)); }
  };
  if (req.method === "GET" && req.url === "/health") { reply(200, { status: "UP" }); return; }
  const supplied = Buffer.from(String(req.headers["x-codec-token"] ?? ""));
  const expected = Buffer.from(token);
  if (supplied.length !== expected.length || !timingSafeEqual(supplied, expected)) { reply(401, { error: "Unauthorized" }); return; }
  if (req.method !== "POST" || !["/validate", "/merge", "/merge-snapshots", "/materialize"].includes(req.url ?? "")) { reply(404, {}); return; }
  if (active >= 16) { reply(503, { error: "Codec busy" }); return; }
  active++;
  try {
    const chunks: Buffer[] = []; let length = 0;
    for await (const chunk of req) {
      length += chunk.length;
      if (length > 24 * 1024 * 1024) { reply(413, {}); return; }
      chunks.push(chunk);
    }
    const body: unknown = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    const result = await pool.run({ path: req.url, body });
    reply(result.error ? 400 : 200, result);
  } catch { reply(400, { error: "Invalid input or codec resource limit" }); }
  finally { active--; }
});
server.requestTimeout = 5000;
server.headersTimeout = 5000;
server.listen(Number(process.env.PORT ?? 8090), process.env.HOST ?? "127.0.0.1");
const stop = () => { pool.close(); server.close(() => process.exit(0)); };
process.on("SIGTERM", stop); process.on("SIGINT", stop);
