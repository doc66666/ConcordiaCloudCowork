import { useEffect, useRef, useState } from "react";
import { Alert, Icon } from "../components";
import type { Session, Workspace } from "../types";
import { runAgent, type AgentEvent } from "./runtime";
import AgentSessions from "./AgentSessions";
import type { MemoryOptions } from "./memory";
import "./agent.css";

export default function AgentPanel({ session, workspace, close, onPendingChange }: {
  session: Session;
  workspace: Workspace | null;
  close: () => void;
  onPendingChange?: (pending: boolean) => void;
}) {
  const [baseUrl, setBaseUrl] = useState("https://api.deepseek.com/v1");
  const [model, setModel] = useState("deepseek-flash");
  const [apiKey, setApiKey] = useState("");
  const [prompt, setPrompt] = useState("");
  const [answer, setAnswer] = useState("");
  const [events, setEvents] = useState<Extract<AgentEvent, { type: "tool" }>[]>([]);
  const [busy, setBusy] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [status, setStatus] = useState("准备就绪");
  const [error, setError] = useState("");
  const [draft, setDraft] = useState<Extract<AgentEvent, { type: "draft" }> | null>(null);
  const [notice, setNotice] = useState("");
  const [memory, setMemory] = useState<MemoryOptions | null>(null);
  const [historyRevision, setHistoryRevision] = useState(0);
  const pendingCallback = useRef(onPendingChange); pendingCallback.current = onPendingChange;
  const hasDraft = draft !== null && !["loaded", "saved"].includes(draft.state);
  useEffect(() => { pendingCallback.current?.(busy || hasDraft); }, [busy, hasDraft]);
  useEffect(() => () => pendingCallback.current?.(false), []);
  const controller = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const mounted = useRef(false);
  const promptField = useRef<HTMLTextAreaElement>(null);
  const closeRef = useRef(close); closeRef.current = close;

  useEffect(() => {
    mounted.current = true;
    const previous = document.activeElement as HTMLElement | null;
    promptField.current?.focus();
    const escape = (event: KeyboardEvent) => {
      if (event.key === "Escape") closeRef.current();
    };
    window.addEventListener("keydown", escape);
    return () => {
      mounted.current = false;
      generation.current++;
      controller.current?.abort();
      window.removeEventListener("keydown", escape);
      if (previous?.isConnected) previous.focus();
    };
  }, []);

  // Also cancel if this component is reused without a parent key.
  useEffect(() => {
    generation.current++;
    controller.current?.abort();
    controller.current = null;
    setBusy(false); setStopping(false); setAnswer(""); setEvents([]); setError(""); setDraft(null); setNotice("");
    setApiKey(""); setPrompt(""); setMemory(null);
    setStatus("准备就绪");
  }, [session.id, workspace?.id]);

  async function start() {
    if (controller.current || !prompt.trim() || !apiKey.trim() || !memory) return;
    if (hasDraft && !window.confirm("助手还有未确认保存的本地草稿。建议先下载；开始新任务会替换这份草稿，是否继续？")) return;
    const abort = new AbortController(), run = ++generation.current;
    controller.current = abort;
    const current = () => mounted.current && generation.current === run;
    setBusy(true); setStopping(false); setAnswer(""); setEvents([]); setError(""); setDraft(null); setNotice(""); setStatus("正在连接模型…");
    try {
      const result = await runAgent({
        config: { baseUrl: baseUrl.trim(), model: model.trim(), apiKey: apiKey.trim() },
        prompt: prompt.trim(),
        memory,
        // Explicitly select public identity fields. Never give the Agent the bearer token.
        context: {
          user: { id: session.id, email: session.email, displayName: session.displayName },
          workspace: workspace ? { id: workspace.id, name: workspace.name } : null,
        },
        signal: abort.signal,
        onEvent: event => {
          if (!current()) return;
          // Cleanup / an ambiguous save can arrive after cancellation. Keep recovery state.
          if (event.type === "draft") { setDraft(event); return; }
          if (event.type === "notice") { setNotice(event.message); return; }
          if (event.type === "file-saved") {
            window.dispatchEvent(new CustomEvent("concordia:file-saved", { detail: event.node }));
            return;
          }
          if (event.type === "business-changed") {
            window.dispatchEvent(new CustomEvent("concordia:business-changed", { detail: event }));
            return;
          }
          if (abort.signal.aborted) return;
          if (event.type === "text") {
            setAnswer(value => value + event.text);
            setStatus("正在生成…");
          } else {
            setEvents(value => [...value.slice(-63), event]);
            setStatus(event.phase === "start" ? "正在执行工具…" : "工具已返回，正在继续处理…");
          }
        },
      });
      if (!current()) return;
      if (result.status === "cancelled" || abort.signal.aborted) setAnswer(value => result.text || value);
      else setAnswer(result.text);
      setStatus(result.status === "cancelled" || abort.signal.aborted ? "已停止，保留已收到的内容" : "本次执行完成");
    } catch (failure) {
      if (!current()) return;
      if (abort.signal.aborted) setStatus("已停止，保留已收到的内容");
      else {
        setStatus("执行未完成");
        setError(failure instanceof Error ? failure.message : "请求失败，请检查模型配置后重试。");
      }
    } finally {
      if (current()) {
        controller.current = null; setBusy(false); setStopping(false);
        setHistoryRevision(value => value + 1);
      }
    }
  }

  return <aside id="agent-panel" className="agent-panel" aria-labelledby="agent-title">
    <header className="agent-heading">
      <div><span className="eyebrow">CONCORDIA AGENT · 文件助手</span><h2 id="agent-title">空间助手</h2></div>
      <button className="icon-button" aria-label="关闭空间助手" onClick={close}><Icon name="close" /></button>
    </header>
    <div className="agent-scroll">
      <p className="agent-context">以 <strong>{session.displayName || session.email}</strong> 的身份操作<br />当前空间：{workspace?.name ?? "尚未选择空间"}</p>
      <AgentSessions key={`${session.id}:${workspace?.id ?? "none"}`} ownerId={session.id} workspaceId={workspace?.id ?? null}
        disabled={busy || hasDraft} revision={historyRevision} onReady={setMemory}
        onSwitch={() => { setAnswer(""); setPrompt(""); setEvents([]); setError(""); setNotice(""); setDraft(null); setStatus("准备就绪"); }} />
      <p className="agent-note">可创建空间、文件夹和文档，邀请成员，移动和重命名文件。支持 MD/TXT/CSV 全文改写、DOCX 基础正文和 XLSX 单元格修改：获取独占锁→下载→客户端修改→上传原文件→释放锁。编辑区有人聚焦时不能取锁。Office 限 5 MiB，提取正文限 64 KiB / 32000 字符。DOCX 复杂排版不保留，XLSX 公式不重算；可下载原文件备份。Yjs 实时文档不走附件覆盖接口。正文会发送到你配置的模型服务；停止不撤销已完成的操作。</p>
      <details className="agent-settings" open>
        <summary>模型接入配置</summary>
        <label>API 地址<input type="url" aria-label="Agent API 地址" value={baseUrl} onChange={e => setBaseUrl(e.target.value)} disabled={busy} spellCheck={false} /></label>
        <label>模型名称<input aria-label="Agent 模型名称" value={model} onChange={e => setModel(e.target.value)} disabled={busy} spellCheck={false} /></label>
        <label>API Key<input type="password" aria-label="Agent API Key" value={apiKey} onChange={e => setApiKey(e.target.value)} disabled={busy} autoComplete="off" spellCheck={false} /></label>
        <small>密钥仅保留在当前面板内存中，关闭面板或切换空间后清除；不写入浏览器存储。浏览器直连需要模型服务允许跨域请求。</small>
      </details>
      <form className="agent-form" onSubmit={event => { event.preventDefault(); void start(); }}>
        <label htmlFor="agent-question">希望助手做什么？</label>
        <textarea ref={promptField} id="agent-question" rows={3} maxLength={4000} value={prompt} onChange={e => setPrompt(e.target.value)} disabled={busy} placeholder="例如：将 readme.md 中的“草稿”改为“正式版”，然后保存。" />
        <div className="agent-actions">
          <button type="submit" className="primary" disabled={busy || !memory || !prompt.trim() || !apiKey.trim() || !baseUrl.trim() || !model.trim()}>开始执行</button>
          <button type="button" className="secondary" disabled={!busy || stopping} onClick={() => { controller.current?.abort(); setStopping(true); setStatus("正在停止…"); }}>{stopping ? "正在停止…" : "停止"}</button>
        </div>
      </form>
      <p className="agent-status" role="status">{status}</p>
      <Alert message={error} />
      {notice && <p className="agent-note">{notice}</p>}
      {draft && <section className="agent-draft" aria-label="助手本地文件">
        <strong>{draft.name}</strong>
        <p>{draft.detail ?? ({ loaded: "已下载，尚未修改", modified: "本地修改尚未保存", saved: "已确认保存到空间", uncertain: "保存结果不确定，请下载草稿并核对服务器文件", "lease-lost": "锁已失效，本地草稿仍保留" })[draft.state]}</p>
        <button type="button" onClick={() => {
          const url = URL.createObjectURL(draft.blob ?? new Blob([draft.text], { type: "text/plain;charset=utf-8" }));
          const link = document.createElement("a"); link.href = url; link.download = draft.name; link.click();
          setTimeout(() => URL.revokeObjectURL(url), 1000);
        }}>下载助手草稿</button>
        {draft.original && <button type="button" onClick={() => {
          const url = URL.createObjectURL(draft.original!);
          const link = document.createElement("a"); link.href = url; link.download = "原件-" + draft.name; link.click();
          setTimeout(() => URL.revokeObjectURL(url), 1000);
        }}>下载原文件备份</button>}
        {hasDraft && <small>停止不等于撤销已发送的保存请求；确认服务器内容前不要重复上传。</small>}
      </section>}
      {events.length > 0 && <details className="agent-tools" open><summary>工具执行记录</summary><ol>{events.map((event, index) => <li key={index}><span>{event.phase === "start" ? "调用" : "返回"} · {event.name}</span>{event.detail && <small>{event.detail}</small>}</li>)}</ol></details>}
      <section className="agent-answer" aria-label="Agent 输出" aria-busy={busy}>
        <h3>回复</h3>
        {answer ? <pre>{answer}</pre> : <p className="muted">回复会逐步显示在这里。</p>}
      </section>
      <small className="agent-footer-note">当前会话会携带历史与已选引用继续执行。停止会中断后续处理，但不能保证模型服务不计费；关闭面板会结束任务并保存已收到的记录，不会自动重做工具操作。</small>
    </div>
  </aside>;
}
