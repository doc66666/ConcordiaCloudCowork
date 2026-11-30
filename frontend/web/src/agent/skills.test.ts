import { expect, it } from "vitest";
import { skillCatalog, skills, skillTools } from "./skills";

it("publishes metadata only, then loads an attributed instruction document on demand", async () => {
  expect(skills.map(s => s.name)).toEqual(["edit-file", "organize-workspace", "write-document"]);
  for (const skill of skills) expect(skillCatalog).not.toContain(skill.instructions);
  const [load] = skillTools(() => {}, () => {});
  const result = JSON.parse(await load.invoke({ name: "edit-file" }));
  expect(result.source).toBe("bundled:skills/edit-file/SKILL.md");
  expect(result.instructions).toContain("open_file_for_edit");
  expect(result.instructions).toContain("save_file");
  expect(result.instructions).toContain("不能绕过");
  expect(JSON.parse(await load.invoke({ name: "../../secret" })).error).toBe("SKILL_NOT_FOUND");
});

it("uses the same cancellation/identity guard before loading a skill", async () => {
  const [load] = skillTools(() => { throw new Error("stopped"); }, () => { throw new Error("must not emit"); });
  await expect(load.invoke({ name: "edit-file" })).rejects.toThrow("stopped");
});
