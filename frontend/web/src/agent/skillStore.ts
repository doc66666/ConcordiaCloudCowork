import { parseDocument } from "yaml";
import { unzipSync } from "fflate";

export interface SkillFile { path: string; content: string; encoding: "utf8" | "base64" }
export interface CustomSkill {
  ownerId: number; name: string; description: string; instructions: string; markdown: string;
  files: SkillFile[]; source: string; enabled: boolean; version: number; updatedAt: number;
}
export function parseSkill(markdown: string) {
  if (markdown.length > 1024 * 1024) throw new Error("SKILL.md 超过 1 MiB。");
  const match = /^\uFEFF?---\s*\r?\n([\s\S]*?)\r?\n---\s*\r?\n([\s\S]*)$/.exec(markdown);
  if (!match) throw new Error("SKILL.md 需要 YAML frontmatter 和 Markdown 正文。");
  const doc = parseDocument(match[1], { uniqueKeys: true });
  if (doc.errors.length) throw new Error("Skill 的 YAML 格式错误。");
  const meta = doc.toJS({ maxAliasCount: 50 });
  if (!meta || typeof meta.name !== "string" || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(meta.name) || meta.name.length > 64)
    throw new Error("Skill name 须为 1～64 位小写字母、数字和单连字符。");
  if (typeof meta.description !== "string" || !meta.description.trim() || meta.description.length > 1024 || !match[2].trim())
    throw new Error("Skill 需要非空 description（最多 1024 字符）和正文。");
  return { name: meta.name as string, description: meta.description.trim() as string, instructions: match[2].trim() };
}
export function skillPath(path: string) {
  if (!path || path.includes("\\") || path.startsWith("/") || path.split("/").some(p => !p || p === "." || p === "..") || /[:\x00]/.test(path))
    throw new Error("Skill 附件路径必须是包内相对路径。");
  return path;
}
export function readSkillPackage(bytes: Uint8Array, filename: string): { markdown: string; files: SkillFile[] } {
  if (bytes.length > 20 * 1024 * 1024) throw new Error("Skill 包超过 20 MiB。");
  const decode = (data: Uint8Array) => new TextDecoder("utf-8", { fatal: true }).decode(data);
  if (!filename.toLowerCase().endsWith(".zip") && !(bytes[0] === 80 && bytes[1] === 75)) return { markdown: decode(bytes), files: [] };
  let total = 0, count = 0;
  const entries = unzipSync(bytes, { filter: entry => {
    total += entry.originalSize; count++;
    if (total > 20 * 1024 * 1024 || count > 500) throw new Error("解压后超过 20 MiB 或 500 个文件。");
    return !entry.name.endsWith("/");
  } });
  const roots = Object.keys(entries).filter(p => p === "SKILL.md" || p.endsWith("/SKILL.md"));
  if (roots.length !== 1) throw new Error("每次导入一个含 SKILL.md 的 Skill 包。");
  const root = roots[0], prefix = root.slice(0, -8);
  for (const path of Object.keys(entries)) skillPath(path);
  const files = Object.entries(entries).filter(([path]) => path.startsWith(prefix) && path !== root).map(([path, content]): SkillFile => {
    const relative = skillPath(path.slice(prefix.length));
    try { return { path: relative, content: decode(content), encoding: "utf8" }; }
    catch { let binary = ""; for (const byte of content) binary += String.fromCharCode(byte);
      return { path: relative, content: btoa(binary), encoding: "base64" }; }
  });
  return { markdown: decode(entries[root]), files };
}
function request<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => { request.onsuccess = () => resolve(request.result); request.onerror = () => reject(new Error("技能库读写失败。")); });
}
export class SkillStore {
  constructor(private database = "concordia-agent-skills-v1") {}
  private async transaction<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore) => Promise<T>): Promise<T> {
    const db = await new Promise<IDBDatabase>((resolve, reject) => {
      if (typeof indexedDB === "undefined") { reject(new Error("当前环境无法使用本机技能库。")); return; }
      const req = indexedDB.open(this.database, 1);
      req.onupgradeneeded = () => req.result.createObjectStore("skills", { keyPath: ["ownerId", "name"] }).createIndex("ownerId", "ownerId");
      req.onsuccess = () => resolve(req.result); req.onerror = req.onblocked = () => reject(new Error("无法打开本机技能库。"));
    });
    try {
      const tx = db.transaction("skills", mode);
      const done = new Promise<void>((resolve, reject) => { tx.oncomplete = () => resolve(); tx.onerror = tx.onabort = () => reject(new Error("技能库保存失败。")); });
      const work = action(tx.objectStore("skills")).catch(error => { try { tx.abort(); } catch { /* complete */ } throw error; });
      return (await Promise.all([work, done]))[0];
    } finally { db.close(); }
  }
  list(ownerId: number): Promise<CustomSkill[]> { return this.transaction("readonly", s => request(s.index("ownerId").getAll(ownerId))); }
  get(ownerId: number, name: string): Promise<CustomSkill | undefined> { return this.transaction("readonly", s => request(s.get([ownerId, name]))); }
  async install(ownerId: number, markdown: string, files: SkillFile[], source: string, expectedVersion: number | null, guard = () => {}) {
    const parsed = parseSkill(markdown), paths = new Set<string>(); let size = markdown.length;
    for (const file of files) {
      skillPath(file.path); size += file.content.length;
      if (file.path === "SKILL.md" || paths.has(file.path) || !["utf8", "base64"].includes(file.encoding)) throw new Error("Skill 附件重复或格式错误。");
      paths.add(file.path);
    }
    if (files.length > 500 || size > 28 * 1024 * 1024) throw new Error("Skill 包体积过大。");
    guard();
    return this.transaction("readwrite", async s => {
      const existing = await request<CustomSkill | undefined>(s.get([ownerId, parsed.name]));
      if ((existing?.version ?? null) !== expectedVersion) throw new Error("Skill 已存在或版本发生变化，请读取后传入正确的 expectedVersion。");
      const row: CustomSkill = { ...parsed, ownerId, markdown, files, source: source.slice(0, 2048), enabled: true,
        version: (existing?.version ?? 0) + 1, updatedAt: Date.now() };
      guard(); await request(s.put(row)); return row;
    });
  }
  async change(ownerId: number, name: string, version: number, enabled: boolean | null, guard = () => {}) {
    guard();
    return this.transaction("readwrite", async s => {
      const row = await request<CustomSkill | undefined>(s.get([ownerId, name]));
      if (!row || row.version !== version) throw new Error("Skill 不存在或版本发生变化。");
      guard();
      if (enabled === null) await request(s.delete([ownerId, name]));
      else await request(s.put({ ...row, enabled, version: row.version + 1, updatedAt: Date.now() }));
    });
  }
}
export const skillStore = new SkillStore();
export async function fetchSkillPackage(url: string, signal: AbortSignal) {
  const endpoint = new URL(url);
  if (!['https:', 'http:'].includes(endpoint.protocol) || endpoint.username || endpoint.password || endpoint.search || endpoint.hash)
    throw new Error("Skill 下载地址应为不带凭据和查询参数的 HTTP(S) 原始文件地址。");
  const response = await fetch(endpoint, { signal: AbortSignal.any([signal, AbortSignal.timeout(30000)]), credentials: "omit", redirect: "error" });
  if (!response.ok || !response.body) throw new Error("Skill 下载失败；可改为上传文件或使用 MCP 获取原文。");
  const reader = response.body.getReader(), chunks: Uint8Array[] = []; let size = 0;
  try { while (true) { const { done, value } = await reader.read(); if (done) break;
    size += value.length; if (size > 20 * 1024 * 1024) throw new Error("Skill 下载超过 20 MiB。"); chunks.push(value);
  } } finally { await reader.cancel(); }
  const bytes = new Uint8Array(size); let offset = 0;
  for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length; }
  return readSkillPackage(bytes, endpoint.pathname);
}
