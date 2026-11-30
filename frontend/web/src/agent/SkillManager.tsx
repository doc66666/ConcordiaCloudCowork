import { useEffect, useRef, useState } from "react";
import { fetchSkillPackage, parseSkill, readSkillPackage, skillStore, type CustomSkill, type SkillFile } from "./skillStore";
import { skills } from "./skills";

const template = '---\nname: my-workflow\ndescription: 描述何时使用这份技能。\n---\n\n# 工作步骤\n\n1. 明确用户目标。\n2. 使用已有工具完成任务。\n';
export default function SkillManager({ ownerId, disabled, revision = 0 }: { ownerId: number; disabled: boolean; revision?: number }) {
  const [installed, setInstalled] = useState<CustomSkill[]>([]), [markdown, setMarkdown] = useState(template);
  const [editing, setEditing] = useState<CustomSkill | null>(null), [files, setFiles] = useState<SkillFile[]>([]);
  const [url, setUrl] = useState(""), [message, setMessage] = useState(""), [busy, setBusy] = useState(false), [refresh, setRefresh] = useState(0);
  const lifetime = useRef(new AbortController());
  useEffect(() => { lifetime.current = new AbortController(); return () => lifetime.current.abort(); }, []);
  const guard = () => lifetime.current.signal.throwIfAborted();
  useEffect(() => { let active = true; void skillStore.list(ownerId).then(rows => { if (active) setInstalled(rows); })
    .catch(() => { if (active) setMessage("本机技能库暂不可用。"); }); return () => { active = false; }; }, [ownerId, revision, refresh]);
  async function action(work: () => Promise<void>) {
    setBusy(true); setMessage("");
    try { guard(); await work(); guard(); setRefresh(v => v + 1); } catch (error) { if (!lifetime.current.signal.aborted) setMessage(error instanceof Error ? error.message : "操作失败。"); }
    finally { if (!lifetime.current.signal.aborted) setBusy(false); }
  }
  const blocked = disabled || busy;
  return <details className="agent-skill-manager"><summary>技能库 · {skills.length} 个内置 / {installed.length} 个自定义</summary>
    <small>可直接编辑、导入文件，或让助手“编写并安装一份 Skill”。自定义技能按账号保存在此浏览器。</small>
    {installed.map(skill => <div className="agent-skill-row" key={skill.name}>
      <strong>{skill.name}</strong><small>v{skill.version} · {skill.enabled ? "已启用" : "已停用"} · {skill.description}</small>
      <div className="agent-extension-actions">
        <button disabled={blocked} onClick={() => { setEditing(skill); setMarkdown(skill.markdown); setFiles(skill.files); }}>编辑</button>
        <button disabled={blocked} onClick={() => void action(async () => {
          await skillStore.change(ownerId, skill.name, skill.version, !skill.enabled, guard); setMessage("已更新启用状态。");
        })}>{skill.enabled ? "停用" : "启用"}</button>
        <button disabled={blocked} onClick={() => void action(async () => {
          await skillStore.change(ownerId, skill.name, skill.version, null, guard); setMessage("已删除自定义技能。");
        })}>删除</button>
      </div>
    </div>)}
    <details><summary>新增或编辑 Skill</summary>
      <label>SKILL.md 原文<textarea aria-label="自定义 Skill 原文" rows={8} value={markdown} disabled={blocked} onChange={event => setMarkdown(event.target.value)} /></label>
      <small>{editing ? `正在更新 ${editing.name} v${editing.version}` : "安装新技能；同名内置指引可被用户版本覆盖。"} · {files.length} 个附件</small>
      <div className="agent-extension-actions">
        <button disabled={blocked} onClick={() => void action(async () => {
          const parsed = parseSkill(markdown);
          if (editing && parsed.name !== editing.name) throw new Error("更新时保留原名称，或点击新建后安装。");
          const row = await skillStore.install(ownerId, markdown, files, editing?.source ?? "user-authored", editing?.version ?? null, guard);
          setEditing(row); setMessage(`已安装 ${row.name} v${row.version}。`);
        })}>保存 Skill</button>
        <button disabled={blocked} onClick={() => { setEditing(null); setMarkdown(template); setFiles([]); }}>新建</button>
      </div>
    </details>
    <label>导入 SKILL.md / ZIP<input type="file" aria-label="导入 Skill 文件" accept=".md,.zip" disabled={blocked} onChange={event => {
      const file = event.target.files?.[0]; event.target.value = "";
      if (file) void action(async () => {
        const bundle = readSkillPackage(new Uint8Array(await file.arrayBuffer()), file.name);
        const row = await skillStore.install(ownerId, bundle.markdown, bundle.files, `upload:${file.name}`, null, guard);
        setMessage(`已导入 ${row.name}。`);
      });
    }} /></label>
    <label>原始文件 URL<input aria-label="Skill URL" type="url" value={url} disabled={blocked} onChange={event => setUrl(event.target.value)} /></label>
    <button disabled={blocked || !url.trim()} onClick={() => void action(async () => {
      const bundle = await fetchSkillPackage(url, lifetime.current.signal);
      const row = await skillStore.install(ownerId, bundle.markdown, bundle.files, url, null, guard); setMessage(`已从 URL 安装 ${row.name}。`);
    })}>从 URL 安装</button>
    <small>支持 YAML 多行说明、references/assets/scripts 附件；安装仅保存数据，不自动运行脚本。网页直接下载需要对方允许跨域。</small>
    {message && <p role="status">{message}</p>}
  </details>;
}
