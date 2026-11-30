import { beforeEach, afterEach, expect, it, vi } from "vitest";
import { zipSync, strToU8 } from "fflate";
import { installHistoryBrowser } from "./history.testSupport";
import { parseSkill, readSkillPackage, SkillStore } from "./skillStore";
import { skillTools } from "./skills";
beforeEach(installHistoryBrowser); afterEach(() => vi.unstubAllGlobals());
const markdown = '---\nname: custom-workflow\ndescription: >\n  一份支持多行\n  描述的技能。\nmetadata:\n  version: "1"\n---\n\n# 工作规则\n先核对资料，再完成用户任务。';
it("parses standard YAML and imports reference/script/binary files without executing them", () => {
  expect(parseSkill(markdown).description).toContain("一份支持多行 描述的技能");
  const bundle = readSkillPackage(zipSync({ 'custom-workflow/SKILL.md': strToU8(markdown), 'custom-workflow/references/note.md': strToU8('原文'),
    'custom-workflow/scripts/example.js': strToU8('throw new Error("never executed")'), 'custom-workflow/assets/data.bin': new Uint8Array([255, 0, 128]) }), 'workflow.zip');
  expect(bundle.files).toHaveLength(3); expect(bundle.files.find(f => f.path.endsWith('.bin'))?.encoding).toBe('base64');
  expect(() => readSkillPackage(zipSync({ 'SKILL.md': strToU8(markdown), '../escape.txt': strToU8('bad') }), 'bad.zip')).toThrow("相对路径");
});
it("persists per-user skills and protects concurrent replacement with expectedVersion", async () => {
  const store = new SkillStore('skills-' + crypto.randomUUID());
  const row = await store.install(11, markdown, [], 'test', null);
  expect(row.version).toBe(1); expect(await store.list(12)).toEqual([]);
  await expect(store.install(11, markdown, [], 'test', null)).rejects.toThrow("版本");
  const results = await Promise.allSettled([store.install(11, markdown, [], 'first', 1), store.install(11, markdown, [], 'second', 1)]);
  expect(results.filter(r => r.status === 'fulfilled')).toHaveLength(1);
  expect((await store.get(11, row.name))?.version).toBe(2);
  await store.change(11, row.name, 2, false); expect((await store.get(11, row.name))?.enabled).toBe(false);
});
it("lets the Agent install then load a skill in the same run, and retains it for a new run", async () => {
  const store = new SkillStore('tools-' + crypto.randomUUID()), emit = vi.fn();
  const tools = skillTools(() => {}, emit, { ownerId: 11, store });
  const invoke = (name: string, args: any) => tools.find(t => t.name === name)!.invoke(args);
  expect(JSON.parse(await invoke('install_skill', { markdown, url: null, files: [], expectedVersion: null })).installed).toBe(true);
  expect(emit).toHaveBeenCalledWith({ type: 'skills-changed' });
  expect(JSON.parse(await invoke('load_skill', { name: 'custom-workflow' })).instructions).toContain('先核对资料');
  const next = skillTools(() => {}, () => {}, { ownerId: 11, store });
  expect(JSON.parse(await next.find(t => t.name === 'list_skills')!.invoke({})).skills.some((s: any) => s.name === 'custom-workflow')).toBe(true);
});
it("checks identity before persisting an installation", async () => {
  const store = new SkillStore('guard-' + crypto.randomUUID());
  await expect(store.install(11, markdown, [], 'test', null, () => { throw new Error('identity changed'); })).rejects.toThrow('identity changed');
  expect(await store.list(11)).toEqual([]);
});
