import { useEffect, useRef, useState } from "react";
import { Alert, Icon } from "../components";
import type { Session, Workspace } from "../types";
import { runAgent, type AgentEvent, type AgentExtensions as ExtensionOptions } from "./runtime";
import AgentExtensions from "./AgentExtensions";
import AgentSessions from "./AgentSessions";
import type { MemoryOptions } from "./memory";
import type { HistoryTurn } from "./history";
import { AgentAttachment, AgentReply, SavedConversation, ToolEvents } from "./AgentConversation";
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
  const [vision, setVision] = useState(false);
  const [extensions, setExtensions] = useState<ExtensionOptions>({ skills: true, maxToolCalls: 32 });
  const [skillRevision, setSkillRevision] = useState(0);
  const [attachments, setAttachments] = useState<Extract<AgentEvent, { type: "attachment" }>[]>([]);
  const [discovering, setDiscovering] = useState(false);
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
  const [turns, setTurns] = useState<HistoryTurn[]>([]);
  const [submittedPrompt, setSubmittedPrompt] = useState("");
  const [awayFromLatest, setAwayFromLatest] = useState(false);
  const lastRun = useRef<string | null>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const followTail = useRef(true);
  const settings = useRef<HTMLDetailsElement>(null);
  const pendingCallback = useRef(onPendingChange); pendingCallback.current = onPendingChange;
  const hasDraft = draft !== null && !["loaded", "saved"].includes(draft.state);
  useEffect(() => { pendingCallback.current?.(busy || hasDraft); }, [busy, hasDraft]);
  useEffect(() => () => pendingCallback.current?.(false), []);
  const controller = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const mounted = useRef(false);
  const promptField = useRef<HTMLTextAreaElement>(null);
  const closeRef = useRef(close); closeRef.current = close;

  function showLatest() {
    followTail.current = true; setAwayFromLatest(false);
    if (scroll.current) scroll.current.scrollTop = scroll.current.scrollHeight;
  }
  useEffect(() => {
    if (followTail.current && scroll.current) scroll.current.scrollTop = scroll.current.scrollHeight;
  }, [answer, turns, events, submittedPrompt, draft, error, notice]);

  function readHistory(history: HistoryTurn[]) {
    setTurns(history);
    // Swap the temporary stream for its saved turn only after it has been read
    // back. Failed requests before history creation must remain visible.
    const run = lastRun.current;
    if (!controller.current && run && history.some(t => t.id === run)) {
      lastRun.current = null; setSubmittedPrompt("");
    }
  }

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
    setExtensions({ skills: true, maxToolCalls: 32 }); setDiscovering(false); setVision(false); setAttachments([]);
    setTurns([]); setSubmittedPrompt(""); lastRun.current = null; showLatest();
    setStatus("准备就绪");
  }, [session.id, workspace?.id]);

  async function start() {
    if (controller.current || discovering || !workspace || !prompt.trim() || !apiKey.trim() || !memory) return;
    if (hasDraft && !window.confirm("助手还有未确认保存的本地草稿。建议先下载；开始新任务会替换这份草稿，是否继续？")) return;
    const abort = new AbortController(), run = ++generation.current;
    const question = prompt.trim();
    lastRun.current = null;
    setSubmittedPrompt(question); setPrompt(""); showLatest();
    if (settings.current) settings.current.open = false;
    controller.current = abort;
    const current = () => mounted.current && generation.current === run;
    setBusy(true); setStopping(false); setAnswer(""); setEvents([]); setError(""); setDraft(null); setNotice(""); setAttachments([]); setStatus("正在连接模型…");
    try {
      const result = await runAgent({
        config: { baseUrl: baseUrl.trim(), model: model.trim(), apiKey: apiKey.trim(), vision },
        prompt: question,
        memory,
        extensions,
        // Explicitly select public identity fields. Never give the Agent the bearer token.
        context: {
          user: { id: session.id, email: session.email, displayName: session.displayName },
          workspace: workspace ? { id: workspace.id, name: workspace.name } : null,
        },
        signal: abort.signal,
        onEvent: event => {
          if (!current()) return;
          if (event.type === "skills-changed") { setSkillRevision(v => v + 1); return; }
          if (event.type === "attachment") { setAttachments(value => [...value, event]); return; }
          if (event.type === "turn-started") { lastRun.current = event.turnId; return; }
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
        setPrompt(question);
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
    <div className="agent-controls">
      <p className="agent-context"><strong>{workspace?.name ?? "请先从侧栏选择工作空间，再开始对话"}</strong><span>以 {session.displayName || session.email} 的身份操作</span></p>
      <AgentSessions key={`${session.id}:${workspace?.id ?? "none"}`} ownerId={session.id} workspaceId={workspace?.id ?? null}
        disabled={busy || hasDraft} revision={historyRevision} onReady={setMemory} onHistory={readHistory}
        onSwitch={() => { setAnswer(""); setPrompt(""); setEvents([]); setError(""); setNotice(""); setDraft(null); setAttachments([]); setStatus("准备就绪"); setTurns([]); setSubmittedPrompt(""); lastRun.current = null; showLatest(); }} />
      <details className="agent-settings" ref={settings}>
        <summary>模型接入配置 <span>{apiKey.trim() ? model : "未配置"}</span></summary>
        <label>API 地址<input type="url" aria-label="Agent API 地址" value={baseUrl} onChange={e => setBaseUrl(e.target.value)} disabled={busy} spellCheck={false} /></label>
        <label>模型名称<input aria-label="Agent 模型名称" value={model} onChange={e => setModel(e.target.value)} disabled={busy} spellCheck={false} /></label>
        <label>API Key<input type="password" aria-label="Agent API Key" value={apiKey} onChange={e => setApiKey(e.target.value)} disabled={busy} autoComplete="off" spellCheck={false} /></label>
        <small>密钥仅保留在当前面板内存中，关闭面板或切换空间后清除；不写入浏览器存储。浏览器直连需要模型服务允许跨域请求。</small>
        <label className="agent-extension-choice"><input type="checkbox" checked={vision} disabled={busy} onChange={e => setVision(e.target.checked)} />模型支持图片输入（将 MCP 图片提供给模型）</label>
        <details className="agent-capabilities"><summary>支持的操作与限制</summary>
          <p>先选择工作空间。助手可整树查找文件、批量只读正文；只读不占编辑锁，写入前仍会拿锁并重读最新内容。支持实时协作文档的正文读取。</p>
          <p>可管理空间、文件夹、文档和成员邀请。支持 MD/TXT/CSV 全文改写、DOCX 基础正文和 XLSX 单元格修改；先获取文件锁再保存，编辑区有人聚焦时不能取锁。</p>
          <p>Office 限 5 MiB，提取正文限 64 KiB / 32000 字符。DOCX 复杂排版不保留，XLSX 公式不重算，可下载原文件备份。Yjs 实时文档不走附件覆盖接口。</p>
          <p>正文会发送到你配置的模型服务。停止或关闭面板会中断后续处理，但不会撤销已完成的操作，也不能保证模型服务不计费。</p>
        </details>
      </details>
      <AgentExtensions key={`extensions:${session.id}:${workspace?.id ?? "none"}`} value={extensions} onChange={setExtensions}
        busy={busy} onDiscovering={setDiscovering} ownerId={session.id} revision={skillRevision} />
    </div>
    <div className="agent-scroll agent-answer" ref={scroll} aria-label="Agent 输出" aria-busy={busy} tabIndex={0} onScroll={event => {
      const node = event.currentTarget;
      followTail.current = node.scrollHeight - node.scrollTop - node.clientHeight < 60;
      setAwayFromLatest(!followTail.current);
    }}>
      {!turns.length && !submittedPrompt && <div className="agent-empty">
        <span className="agent-empty-mark" aria-hidden="true">✦</span>
        <h3>从一个想法开始</h3><p>写一份文档，整理空间，<br />或接着另一个会话的思路继续。</p>
        <small>回复会逐步显示在这里。</small>
      </div>}
      <SavedConversation turns={turns} />
      {submittedPrompt && <div className="agent-turn agent-live-turn">
        <article className="agent-message agent-message-user"><span className="agent-message-label">你</span><p>{submittedPrompt}</p></article>
        <article className="agent-message agent-message-assistant">
          <span className="agent-message-label">空间助手 {busy && <small className="agent-working">处理中</small>}</span>
          {answer ? <AgentReply text={answer} /> : <p className="muted">{busy ? status : "本次没有收到回复。"}</p>}
          <ToolEvents events={events} />
        </article>
      </div>}
      <Alert message={error} />
      {notice && <p className="agent-note">{notice}</p>}
      {attachments.map((attachment, i) => <AgentAttachment key={i} attachment={attachment} />)}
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
    </div>
    <footer className="agent-composer">
      {awayFromLatest && <button type="button" className="agent-latest" onClick={showLatest}>↓ 回到最新消息</button>}
      <p className="agent-status" role="status"><span className={busy ? "agent-status-dot is-busy" : "agent-status-dot"} />{status}</p>
      <form className="agent-form" onSubmit={event => { event.preventDefault(); void start(); }}>
        <label htmlFor="agent-question" className="agent-sr-only">希望助手做什么？</label>
        <textarea ref={promptField} id="agent-question" rows={3} maxLength={4000} value={prompt} onChange={e => setPrompt(e.target.value)} disabled={busy}
          onKeyDown={event => {
            if (event.key === "Enter" && (event.ctrlKey || event.metaKey) && !event.nativeEvent.isComposing) { event.preventDefault(); event.currentTarget.form?.requestSubmit(); }
          }} placeholder="输入你的要求，例如：帮我整理项目说明…" />
        <div className="agent-actions"><span>{apiKey.trim() ? "Ctrl / ⌘ + Enter 发送" : <button type="button" className="agent-configure" onClick={() => {
          if (settings.current) settings.current.open = true;
          settings.current?.querySelector<HTMLInputElement>('input[type="password"]')?.focus();
        }}>先配置模型，即可开始</button>}</span>
          {busy ? <button type="button" className="secondary" disabled={stopping} onClick={() => { controller.current?.abort(); setStopping(true); setStatus("正在停止…"); }}>{stopping ? "正在停止…" : "停止"}</button>
            : <button type="submit" className="primary" disabled={!workspace || discovering || !memory || !prompt.trim() || !apiKey.trim() || !baseUrl.trim() || !model.trim()}>发送</button>}
        </div>
      </form>
      <small className="agent-footer-note">历史保存在本机 · 停止不会撤销已完成的操作</small>
    </footer>
  </aside>;
}
