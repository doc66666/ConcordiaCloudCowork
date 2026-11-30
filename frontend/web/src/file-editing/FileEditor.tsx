import { lazy, Suspense, useEffect, useRef, useState } from "react";
import type ExcelJS from "exceljs";
import type { JSONContent } from "@tiptap/react";
import ReactMarkdown from "react-markdown";
import { api, ApiError, errorText } from "../api";
import type { DocumentNode } from "../types";
import { Alert } from "../components";
import CodeEditor from "../CodeEditor";
import SheetEditor from "./SheetEditor";
import { extension, decodeText, loadWorkbook, exportWorkbook, importDocx, exportDocx } from "./formats";
import { useFileEditLease } from "./useFileEditLease";
import { fileDrafts, type FileDraft, type DraftContent } from "./drafts";
import "./editor.css";
const RichEditor = lazy(() => import("./RichEditor"));

export default function FileEditor({ workspaceId, node, canEdit, active = true, preserveOriginal = true, onDirty, onSaved }: {
  workspaceId: number; node: DocumentNode; canEdit: boolean; active?: boolean; preserveOriginal?: boolean; onDirty: (dirty: boolean) => void; onSaved: (node: DocumentNode) => void;
}) {
  const [current, setCurrent] = useState(node), [text, setText] = useState(""), [html, setHtml] = useState("");
  const [book, setBook] = useState<ExcelJS.Workbook>(), [loading, setLoading] = useState(true), [loaded, setLoaded] = useState(false);
  const [dirty, setDirty] = useState(false), [saving, setSaving] = useState(false), [error, setError] = useState(""), [notice, setNotice] = useState("");
  const [reload, setReload] = useState(0), [copy, setCopy] = useState(preserveOriginal && ["xlsx", "docx"].includes(extension(node.name)));
  const [preview, setPreview] = useState(true), [locked, setLocked] = useState(false);
  const ownerId = useRef(api.currentUserId() ?? "").current;
  const draftId = useRef(crypto.randomUUID()), localDraft = useRef<FileDraft | null>(null);
  const copyTarget = useRef<string | undefined>(undefined), saveHash = useRef<string | undefined>(undefined);
  const [uncertain, setUncertain] = useState(false), [checking, setChecking] = useState(false);
  const [localStatus, setLocalStatus] = useState(""), [recoverable, setRecoverable] = useState<FileDraft[]>([]);
  const [initialJson, setInitialJson] = useState<JSONContent>(), [richVersion, setRichVersion] = useState(0);
  const json = useRef<JSONContent>({ type: "doc", content: [{ type: "paragraph" }] });
  const callbacks = useRef({ onDirty, onSaved }); callbacks.current = { onDirty, onSaved };
  const bom = useRef(false), crlf = useRef(false), savingRef = useRef(false);
  const ext = extension(current.name), table = ext === "csv" || ext === "xlsx", word = ext === "docx";
  const editing = useFileEditLease(workspaceId, current.id, canEdit && !locked && loaded && !loading, active);
  const unavailable = !canEdit || locked || saving || loading || !active || uncertain;
  const disabled = unavailable || !editing.granted;
  useEffect(() => { callbacks.current.onDirty(dirty); }, [dirty]);
  useEffect(() => () => callbacks.current.onDirty(false), []);
  function snapshot(): DraftContent {
    if (table && book) return { kind: "sheet", model: book.model, csv: ext === "csv" };
    if (word) return { kind: "word", json: json.current };
    return { kind: "text", text, bom: bom.current, crlf: crlf.current };
  }
  async function persist(content: DraftContent, isUncertain = uncertain) {
    const draft: FileDraft = { id: draftId.current, revision: crypto.randomUUID(), ownerId, workspaceId,
      nodeId: current.id, name: current.name, rowVersion: current.rowVersion, updatedAt: Date.now(), source: "human",
      content, copy, copyTarget: copyTarget.current, uncertain: isUncertain, saveHash: saveHash.current };
    localDraft.current = draft; setLocalStatus("正在保留本地草稿…");
    try { await fileDrafts.save(draft); if (localDraft.current?.revision === draft.revision) setLocalStatus("本地草稿已保留"); }
    catch (e) { setLocalStatus("本地草稿未能落盘，请下载当前内容。" + errorText(e)); }
  }
  function changed(content: DraftContent) { setDirty(true); void persist(content); }
  async function clearDraft(saved = localDraft.current) {
    if (saved) await fileDrafts.remove(saved.id, saved.revision).catch(e => setLocalStatus(errorText(e)));
    if (localDraft.current?.revision === saved?.revision) localDraft.current = null;
  }
  async function restore(draft: FileDraft) {
    try {
      // Block publishing before rendering the draft or awaiting IndexedDB writes.
      if (draft.rowVersion !== current.rowVersion) { setLocked(true); setError("服务器版本已变化，恢复内容仅供下载比较，请勿直接覆盖。"); }
      if (draft.content.kind === "text") { setText(draft.content.text); bom.current = draft.content.bom; crlf.current = draft.content.crlf; }
      else if (draft.content.kind === "sheet") { const { default: Excel } = await import("exceljs"); const restored = new Excel.Workbook(); restored.model = draft.content.model; setBook(restored); setRichVersion(v => v + 1); }
      else if (draft.content.kind === "word") { json.current = draft.content.json; setInitialJson(draft.content.json); setRichVersion(v => v + 1); }
      else return;
      copyTarget.current = draft.copyTarget; saveHash.current = draft.saveHash; setCopy(Boolean(draft.copy)); setUncertain(Boolean(draft.uncertain));
      setDirty(true); setRecoverable([]);
      const fork = { ...draft, id: draftId.current, revision: crypto.randomUUID(), updatedAt: Date.now() };
      localDraft.current = fork; await fileDrafts.save(fork); await fileDrafts.remove(draft.id, draft.revision);
      setLocalStatus("本地草稿已恢复");
    } catch (e) { setLocalStatus(errorText(e)); }
  }
  useEffect(() => {
    if (node.id !== current.id || node.rowVersion <= current.rowVersion || saving) return;
    if (dirty) setError("服务器已有新版本。你的未保存修改仍保留，请先下载备份，再重新加载比较。");
    else setReload(value => value + 1);
  }, [node.id, node.rowVersion, current.id, current.rowVersion, dirty, saving]);
  useEffect(() => {
    const abort = new AbortController();
    setLoading(true); setLoaded(false); setError(""); setNotice(""); setBook(undefined);
    void fileDrafts.list(ownerId).then(rows => { if (!abort.signal.aborted) setRecoverable(rows.filter(d => d.workspaceId === workspaceId && d.nodeId === node.id && d.source === "human" && d.id !== draftId.current)); }).catch(e => { if (!abort.signal.aborted) setLocalStatus(errorText(e)); });
    void (async () => {
      try {
        const metadata = await api.request<DocumentNode>(`/workspaces/${workspaceId}/files/${current.id}`, { signal: abort.signal });
        if (extension(metadata.name) !== extension(node.name)) throw new Error("文件类型已变化，请关闭此标签后重新打开。");
        const blob = await api.request<Blob>(`/workspaces/${workspaceId}/files/${current.id}/content?rowVersion=${metadata.rowVersion}`, { signal: abort.signal }, true);
        const bytes = await blob.arrayBuffer();
        let workbook: ExcelJS.Workbook | undefined, content = "", rich = "";
        if (table) workbook = await loadWorkbook(bytes, ext === "csv");
        else if (word) rich = await importDocx(bytes);
        else content = decodeText(bytes);
        if (abort.signal.aborted) return;
        bom.current = new Uint8Array(bytes.slice(0, 3)).join(",") === "239,187,191";
        crlf.current = content.includes("\r\n");
        // CodeMirror's document uses LF positions. Keep the original line-ending choice
        // separately so a CRLF reload does not introduce a second visual line break.
        setCurrent(metadata); setText(content.replace(/\r\n/g, "\n")); setHtml(rich); setBook(workbook); setDirty(false); setLocked(false); setLoaded(true);
        setInitialJson(undefined); setRichVersion(v => v + 1); setUncertain(false);
      } catch (e) { if (!abort.signal.aborted) setError(errorText(e)); }
      finally { if (!abort.signal.aborted) setLoading(false); }
    })();
    return () => abort.abort();
  }, [workspaceId, reload]);

  async function bytes(): Promise<Blob> {
    if (table) return exportWorkbook(book!, ext === "csv");
    if (word) return exportDocx(json.current);
    const body = crlf.current ? text.replace(/\r?\n/g, "\r\n") : text;
    return new Blob([(bom.current ? "\uFEFF" : "") + body], { type: "text/plain;charset=utf-8" });
  }
  async function download() {
    try {
      const url = URL.createObjectURL(await bytes()), a = document.createElement("a");
      a.href = url; a.download = current.name; a.click(); setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { setError(errorText(e)); }
  }
  async function save() {
    if (unavailable || savingRef.current || !dirty) return;
    savingRef.current = true; setSaving(true); setError(""); setNotice("");
    let sent = false;
    try {
      // Clicking Save moves focus away from the content. A temporary HUMAN permit still
      // protects the entire conversion/upload, and competes atomically with the Agent.
      const saved = await editing.withLease(async (lease, signal) => {
        const content = await bytes();
        if (content.size > 10 * 1024 * 1024) throw new Error("保存结果超过 10 MiB，请下载当前内容。");
        const form = new FormData();
        copyTarget.current ??= current.name.slice(0, -(ext.length + 1)).slice(0, 180) + "-编辑副本-" + crypto.randomUUID() + "." + ext;
        const name = copy ? copyTarget.current : current.name;
        saveHash.current = await digest(content);
        await persist(snapshot(), true);
        form.append("file", content, name);
        if (copy && current.parentId != null) form.append("parentId", String(current.parentId));
        const path = `/workspaces/${workspaceId}/files` + (copy ? "" : `/${current.id}/content?rowVersion=${current.rowVersion}&leaseToken=${encodeURIComponent(lease.token)}`);
        sent = true;
        return api.request<DocumentNode>(path, { method: copy ? "POST" : "PUT", body: form, signal });
      });
      await clearDraft(); setLocalStatus("");
      setCurrent(saved); setDirty(false); setCopy(false); setNotice("已保存到空间"); callbacks.current.onDirty(false); callbacks.current.onSaved(saved);
    } catch (e) {
      const unknown = sent && (!(e instanceof ApiError) || e.status < 400 || e.status >= 500 || e.status === 408 || (copy && e.status === 409) || e.code === "SESSION_CHANGED");
      setUncertain(unknown); await persist(snapshot(), unknown);
      if (e instanceof ApiError && ["FILE_EDIT_BUSY", "FILE_EDIT_LEASE_LOST"].includes(e.code)) setError("文件正被 Agent 独占编辑，或编辑许可已过期，未保存。你的修改仍保留，请稍后重试或下载备份。");
      else if (e instanceof ApiError && e.status === 409) setError("文件已被其他人修改、移动或重命名，未覆盖服务器内容。请先下载当前修改，再重新加载比较。");
      else if (e instanceof ApiError && [403, 404].includes(e.status)) { setLocked(true); setError("文件已删除或编辑权限已变化。当前修改仍保留，请下载备份。"); }
      else setError(errorText(e) + " 当前修改仍保留；若保存结果不确定，请先下载备份再重新加载核对。");
    } finally { savingRef.current = false; setSaving(false); }
  }
  async function digest(blob: Blob) {
    return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", await blob.arrayBuffer()))).map(v => v.toString(16).padStart(2, "0")).join("");
  }
  async function verifySave() {
    setChecking(true); setError("");
    try {
      let candidate: DocumentNode | undefined;
      if (copy) {
        let after = 0;
        for (let page = 0; page < 100; page++) {
          const rows = await api.request<DocumentNode[]>(`/workspaces/${workspaceId}/nodes?limit=100&afterId=${after}${current.parentId == null ? "" : "&parentId=" + current.parentId}`);
          candidate = rows.find(n => n.name === copyTarget.current);
          if (candidate || rows.length < 100) break;
          after = rows.at(-1)!.id;
          if (page === 99) throw new Error("目录较大，尚未完成核对，请下载草稿后在目录查找目标文件。");
        }
      } else candidate = await api.request<DocumentNode>(`/workspaces/${workspaceId}/files/${current.id}`);
      if (candidate) {
        const blob = await api.download(`/workspaces/${workspaceId}/files/${candidate.id}/content?rowVersion=${candidate.rowVersion}`);
        if (await digest(blob) === saveHash.current && (!copy || String(candidate.createdBy) === ownerId)) {
          await clearDraft(); setUncertain(false); setDirty(false); setCurrent(candidate); setCopy(false); setLocalStatus("");
          setNotice("已核对保存结果，服务器内容与本次提交一致"); callbacks.current.onDirty(false); callbacks.current.onSaved(candidate); return;
        }
        if (copy || candidate.rowVersion !== current.rowVersion) throw new Error("目标内容与本次提交不同，未覆盖任何文件，请下载草稿后比较。");
      }
      setUncertain(false); await persist(snapshot(), false);
      setNotice("尚未发现本次保存内容，可以重试。副本将沿用相同名称，不会另建随机副本。");
    } catch (e) { setError(errorText(e)); } finally { setChecking(false); }
  }
  return <section ref={editing.root} className="file-editor" aria-label={`编辑 ${current.name}`}>
    <header className="preview-toolbar"><span title={current.name}>{current.name} · {!canEdit || locked ? "只读" : dirty ? "未保存" : "已载入"}</span>
      <button onClick={() => { if (!dirty || window.confirm("重新加载会丢弃当前编辑内容，本地草稿仍可下载，是否继续？")) { draftId.current = crypto.randomUUID(); localDraft.current = null; copyTarget.current = undefined; saveHash.current = undefined; setReload(v => v + 1); } }} disabled={saving || loading || checking}>重新加载</button>
      {loaded && <button onClick={() => void download()} disabled={saving}>下载当前内容</button>}
      {loaded && canEdit && !locked && <button className="primary" disabled={!dirty || saving || loading || !active || uncertain} onClick={() => void save()}>{saving ? "正在保存…" : copy ? "另存编辑副本" : "保存"}</button>}
    </header>
    <Alert message={error} />{notice && <p className="edit-notice" role="status">{notice}</p>}
    {localStatus && <p className="edit-hint" role="status">{localStatus}</p>}
    {uncertain && <p className="edit-hint">保存结果不确定，已暂停重复提交。<button disabled={checking} onClick={() => void verifySave()}>{checking ? "正在核对…" : "核对保存结果"}</button></p>}
    {loaded && !dirty && recoverable.map(d => <p className="edit-hint" key={d.id}>发现本机未保存内容（{new Date(d.updatedAt).toLocaleString()}）<button onClick={() => void restore(d)}>恢复本地草稿</button></p>)}
    {editing.notice && <p className="edit-hint" role="status">{editing.notice}</p>}
    {loading && <p className="preview-empty" role="status">正在加载编辑器…</p>}
    {loaded && !loading && <>
      {(word || ext === "xlsx") && <p className="edit-hint">基础编辑模式：首次保存为副本，保留原件。{word ? "仅保留正文、标题、列表和简单表格；图片、分页、页眉页脚、批注及复杂样式不保留。" : "不保证图表、透视表等高级特性保留；公式不重算，显示的缓存结果可能过期。"}</p>}
      {ext === "csv" && <p className="edit-hint">CSV 保存为 UTF-8 BOM、逗号分隔；字段按文本编辑。</p>}
      {table && book ? <SheetEditor key={richVersion} book={book} disabled={disabled} onChange={() => changed({ kind: "sheet", model: book.model, csv: ext === "csv" })} /> : word ?
        <Suspense fallback={<p className="preview-empty">正在加载文档编辑器…</p>}><RichEditor key={richVersion} html={html} initialJson={initialJson} disabled={disabled} onChange={(value, edited) => { json.current = value; if (edited) changed({ kind: "word", json: value }); }} /></Suspense> : <>
          {["md", "markdown"].includes(ext) && <div className="edit-tools"><button onClick={() => setPreview(v => !v)}>{preview ? "隐藏预览" : "显示预览"}</button></div>}
          <div className={preview && ["md", "markdown"].includes(ext) ? "text-edit-layout split" : "text-edit-layout"}>
            <CodeEditor text={text} readOnly={disabled} name={current.name} onEdit={value => { setText(value); changed({ kind: "text", text: value, bom: bom.current, crlf: crlf.current }); }} />
            {preview && ["md", "markdown"].includes(ext) && <article className="markdown-preview"><ReactMarkdown skipHtml components={{ img: ({ alt }) => <span>[图片：{alt}]</span> }}>{text}</ReactMarkdown></article>}
          </div></>}
    </>}
  </section>;
}
