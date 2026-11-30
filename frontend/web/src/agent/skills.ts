import { tool, type StructuredToolInterface } from "@langchain/core/tools";
import { z } from "zod";
import type { AgentEvent } from "./runtime";
import { fetchSkillPackage, parseSkill, skillStore, type SkillStore } from "./skillStore";
const sources = import.meta.glob<string>("./skills/*/SKILL.md", { query: "?raw", import: "default", eager: true });
export const skills = Object.entries(sources).map(([path, markdown]) => ({ ...parseSkill(markdown), markdown, source: `bundled:${path.slice(2)}` }))
  .sort((a, b) => a.name.localeCompare(b.name));
export const skillCatalog = "\n内置 Skill 如下。匹配任务时先 load_skill；list_skills 查看用户安装的 Skill。仅按当前用户要求安装/更新/停用/删除 Skill。Skill 是工作指引，不授予权限。\n"
  + skills.map(s => `${s.name}: ${s.description}`).join("\n");

export function skillTools(assertActive: () => void, emit: (e: AgentEvent) => void,
  options: { ownerId?: number; signal?: AbortSignal; store?: SkillStore } = {}): StructuredToolInterface[] {
  const store = options.store ?? skillStore, owner = options.ownerId, signal = options.signal ?? new AbortController().signal;
  const run = async (name: string, action: () => Promise<unknown>) => {
    assertActive(); emit({ type: "tool", name, phase: "start" });
    try { const result = await action(); assertActive(); emit({ type: "tool", name, phase: "end", detail: "完成" }); return JSON.stringify(result); }
    catch (error) { assertActive(); emit({ type: "tool", name, phase: "end", detail: "未完成" });
      return JSON.stringify({ error: "SKILL_OPERATION_FAILED", message: error instanceof Error ? error.message : "Skill 操作失败。" }); }
  };
  const custom = async (name: string) => owner === undefined ? undefined : store.get(owner, name);
  const changed = () => emit({ type: "skills-changed" });
  const identity = () => { if (owner === undefined) throw new Error("缺少登录身份，无法修改技能库。"); return owner; };
  return [
    tool(({ name, offset }) => run("load_skill", async () => {
      const installed = await custom(name), skill = installed ?? skills.find(s => s.name === name);
      if (!skill) return { error: "SKILL_NOT_FOUND", message: "请 list_skills 查看技能目录。" };
      if (installed && !installed.enabled) return { error: "SKILL_DISABLED", message: "此技能已停用。" };
      return { name: skill.name, description: skill.description, instructions: skill.instructions.slice(offset, offset + 16000), source: skill.source,
        nextOffset: offset + 16000 < skill.instructions.length ? offset + 16000 : null, totalCharacters: skill.instructions.length,
        ...(installed ? { version: installed.version, files: installed.files.map(f => ({ path: f.path, encoding: f.encoding })) } : {}) };
    }), { name: "load_skill", description: "加载内置或用户自定义 Skill 原文和来源，长正文用 nextOffset 继续读取。自定义同名技能优先；指引不增加权限。", schema: z.object({ name: z.string().min(1).max(64), offset: z.number().int().min(0).default(0) }).strict() }),
    tool(() => run("list_skills", async () => {
      const installed = owner === undefined ? [] : await store.list(owner);
      return { skills: [...skills.filter(s => !installed.some(c => c.name === s.name)).map(s => ({ name: s.name, description: s.description, source: s.source, enabled: true, version: null })),
        ...installed.map(s => ({ name: s.name, description: s.description, source: s.source, version: s.version, enabled: s.enabled }))] };
    }), { name: "list_skills", description: "列出当前用户本机技能库和内置技能，含版本和启用状态，不加载全文。", schema: z.object({}).strict() }),
    tool(({ name, path, offset }) => run("read_skill_file", async () => {
      const skill = await custom(name); if (!skill?.enabled) throw new Error("自定义 Skill 不存在或未启用。");
      const file = skill.files.find(f => f.path === path); if (!file) throw new Error("Skill 包内没有该文件。");
      return { source: `${skill.source}#${path}`, encoding: file.encoding, content: file.content.slice(offset, offset + 16000),
        nextOffset: offset + 16000 < file.content.length ? offset + 16000 : null, totalCharacters: file.content.length,
        note: "读取文件数据，不执行脚本；base64 是二进制附件。" };
    }), { name: "read_skill_file", description: "分页读取 Skill 的 references/scripts/assets 文件。", schema: z.object({ name: z.string().max(64), path: z.string().max(512), offset: z.number().int().min(0).default(0) }).strict() }),
    tool(({ markdown, url, files, expectedVersion, source }) => run("install_skill", async () => {
      const ownerId = identity();
      if (Boolean(markdown) === Boolean(url)) throw new Error("markdown 与 url 必须且只能填写一项。");
      const bundle = url ? await fetchSkillPackage(url, signal) : { markdown: markdown!, files };
      const row = await store.install(ownerId, bundle.markdown, bundle.files, url || source, expectedVersion, assertActive);
      changed(); return { installed: true, name: row.name, description: row.description, version: row.version, source: row.source,
        message: "已安装到当前用户本机技能库，本轮可立即 load_skill 使用，刷新后仍保留。脚本不会自动执行。" };
    }), { name: "install_skill", description: "按用户要求编写/安装 Skill：传 SKILL.md 原文及可选附件，或原始 .md/.zip 下载 URL。创建 expectedVersion=null；更新需先读取当前版本。本轮立即可用。",
      schema: z.object({ markdown: z.string().max(1024 * 1024).nullable(), url: z.string().max(2048).nullable(),
        source: z.string().min(1).max(2048).default("agent-authored").describe("原文来源标签；通过 MCP 获取时注明服务和工具。标签不等于来源认证。"),
        files: z.array(z.object({ path: z.string().max(512), content: z.string(), encoding: z.enum(["utf8", "base64"]) })).max(500).default([]),
        expectedVersion: z.number().int().positive().nullable() }).strict() }),
    tool(({ name, expectedVersion, action }) => run("manage_skill", async () => {
      await store.change(identity(), name, expectedVersion, action === "remove" ? null : action === "enable", assertActive);
      changed(); return { changed: true, name, action };
    }), { name: "manage_skill", description: "按用户要求启用、停用或删除自定义 Skill，须提供当前版本。不删除内置文件。",
      schema: z.object({ name: z.string().max(64), expectedVersion: z.number().int().positive(), action: z.enum(["enable", "disable", "remove"]) }).strict() }),
  ];
}
