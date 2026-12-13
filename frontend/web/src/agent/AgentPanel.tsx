import { useEffect, useRef, useState } from "react";
import { Alert, Icon } from "../components";
import type { Session, Workspace } from "../types";
import { runAgent, type AgentEvent, type AgentExtensions as ExtensionOptions } from "./runtime";
import AgentExtensions from "./AgentExtensions";
import AgentSessions from "./AgentSessions";
import type { MemoryOptions } from "./memory";
import type { DisplayTurn } from "./history";
import { AgentAttachment, SavedConversation } from "./AgentConversation";
import { protocols, type ThinkingProtocol } from "./reasoning";
import "./agent.css";
import { loadPreferences, savePreferences, clearPreferences, defaultPreferences } from "./preferences";
import { useFloatingPanel } from "./useFloatingPanel";

export default function AgentPanel({ session, workspace, close, onPendingChange }: {
  session: Session;
  workspace: Workspace | null;
  close: () => void;
  onPendingChange?: (pending: boolean) => void;
}) {
  const [preferences, setPreferences] = useState(() => loadPreferences(String(session.id)));
  const { baseUrl, model, apiKey, vision } = preferences;
  const floating = useFloatingPanel();
  const [storageNotice, setStorageNotice] = useState("");
  function configure(patch: Partial<typeof preferences>) {
    const next = { ...preferences, ...patch }; setPreferences(next);
    try { savePreferences(String(session.id), next); setStorageNotice(""); }
    catch { setStorageNotice("浏览器未允许保存设置，本次仍可使用；关闭页面后需要重新填写。"); }
  }
  useEffect(() => { setPreferences(loadPreferences(String(session.id))); }, [session.id]);
  const [view, setView] = useState<"chat" | "sessions" | "settings">("chat");
  const [extensions, setExtensions] = useState<ExtensionOptions>({ skills: true, maxToolCalls: 32 });
  const [skillRevision, setSkillRevision] = useState(0);
  const [attachments, setAttachments] = useState<Extract<AgentEvent, { type: "attachment" }>[]>([]);
  const [discovering, setDiscovering] = useState(false);
  const [prompt, setPrompt] = useState("");
  const [answer, setAnswer] = useState("");
  const [thinkingText, setThinkingText] = useState("");
  const [events, setEvents] = useState<Extract<AgentEvent, { type: "tool" }>[]>([]);
  const [busy, setBusy] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [status, setStatus] = useState("准备就绪");
  const [error, setError] = useState("");
  const [draft, setDraft] = useState<Extract<AgentEvent, { type: "draft" }> | null>(null);
  const [notice, setNotice] = useState("");
  const [memory, setMemory] = useState<MemoryOptions | null>(null);
  const [historyRevision, setHistoryRevision] = useState(0);
  const [turns, setTurns] = useState<DisplayTurn[]>([]);
  const [submittedPrompt, setSubmittedPrompt] = useState("");
  const [awayFromLatest, setAwayFromLatest] = useState(false);
  const lastRun = useRef<string | null>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const preferencesScroll = useRef<HTMLDivElement>(null);
  const followTail = useRef(true);
  const settings = useRef<HTMLElement>(null);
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
  }, [answer, thinkingText, turns, events, submittedPrompt, draft, error, notice]);
  useEffect(() => {
    if (view === "settings" && preferencesScroll.current) preferencesScroll.current.scrollTop = 0;
  }, [view]);
  useEffect(() => {
    const area = scroll.current;
    if (!area || typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(() => { if (followTail.current) area.scrollTop = area.scrollHeight; });
    observer.observe(area); return () => observer.disconnect();
  }, []);

  function readHistory(history: DisplayTurn[]) {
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
    setPrompt(""); setMemory(null); setThinkingText("");
    setExtensions({ skills: true, maxToolCalls: 32 }); setDiscovering(false); setAttachments([]);
    setTurns([]); setSubmittedPrompt(""); lastRun.current = null; showLatest();
    setStatus("准备就绪");
  }, [session.id, workspace?.id]);

  async function start() {
    if (controller.current || discovering || !workspace || !prompt.trim() || !apiKey.trim() || !memory) return;
    if (hasDraft && !window.confirm("助手还有未确认保存的本地草稿。建议先下载；开始新任务会替换这份草稿，是否继续？")) return;
    const abort = new AbortController(), run = ++generation.current;
    const question = prompt.trim();
    lastRun.current = null;
    setSubmittedPrompt(question); setPrompt(""); setThinkingText(""); showLatest();
    setView("chat");
    controller.current = abort;
    const current = () => mounted.current && generation.current === run;
    setBusy(true); setStopping(false); setAnswer(""); setEvents([]); setError(""); setDraft(null); setNotice(""); setAttachments([]); setStatus("正在连接模型…");
    try {
      const result = await runAgent({
        config: { ...preferences, baseUrl: baseUrl.trim(), model: model.trim(), apiKey: apiKey.trim() },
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
          if (event.type === "thinking") {
            setThinkingText(value => value + event.text);
            setStatus("正在思考…");
          } else if (event.type === "text") {
            setAnswer(value => value + event.text);
            setStatus("正在生成…");
          } else {
            setEvents(value => [...value, event]);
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

  return <aside id="agent-panel" className="agent-panel" style={floating.style} aria-labelledby="agent-title">
    <header className="agent-heading" onPointerDown={floating.move} onDoubleClick={floating.reset} title="拖动标题栏移动窗口；双击恢复位置">
      <div><span className="eyebrow">CONCORDIA AGENT</span><h2 id="agent-title">空间助手 <span className="agent-workspace-name">{workspace?.name ?? "未选择空间"}</span></h2></div>
      <div className="agent-window-actions"><button className="icon-button" aria-label="恢复助手窗口位置" onClick={floating.reset}>↗</button><button className="icon-button" aria-label="关闭空间助手" onClick={close}><Icon name="close" /></button></div>
    </header>
    <nav className="agent-navigation" aria-label="助手功能">
      <button type="button" aria-pressed={view === "chat"} onClick={() => setView("chat")}>对话</button>
      <button type="button" aria-pressed={view === "sessions"} onClick={() => setView("sessions")}>会话与记忆</button>
      <button type="button" aria-pressed={view === "settings"} onClick={() => setView("settings")}>设置</button>
      <span className="agent-model-badge">{apiKey.trim() ? model : "尚未连接模型"}</span>
    </nav>
    <div className={`agent-controls ${view === "sessions" ? "is-managing" : ""}`} hidden={view === "settings"}>
      <p className="agent-context"><strong>{workspace?.name ?? "请先从侧栏选择工作空间，再开始对话"}</strong><span>以 {session.displayName || session.email} 的身份操作</span></p>
      <AgentSessions key={`${session.id}:${workspace?.id ?? "none"}`} ownerId={session.id} workspaceId={workspace?.id ?? null}
        expanded={view === "sessions"}
        disabled={busy || hasDraft} revision={historyRevision} onReady={setMemory} onHistory={readHistory}
        onSwitch={() => { setAnswer(""); setThinkingText(""); setPrompt(""); setEvents([]); setError(""); setNotice(""); setDraft(null); setAttachments([]); setStatus("准备就绪"); setTurns([]); setSubmittedPrompt(""); lastRun.current = null; showLatest(); }} />
    </div>
    <div className="agent-preferences" ref={preferencesScroll} hidden={view !== "settings"}>
      <div className="agent-page-title"><h3>助手设置</h3><p>连接你的模型，按需添加工具和技能。</p></div>
      <section className="agent-settings agent-setting-card" ref={settings} aria-label="模型接入配置">
        <div className="agent-card-heading"><span className="agent-card-icon">◇</span><div><h4>模型连接</h4><p>支持 OpenAI 兼容接口，直接从当前浏览器调用。</p></div></div>
        <label>API 地址<input type="url" aria-label="Agent API 地址" value={baseUrl} onChange={e => configure({ baseUrl: e.target.value })} disabled={busy} spellCheck={false} /></label>
        <label>模型名称<input aria-label="Agent 模型名称" value={model} onChange={e => configure({ model: e.target.value })} disabled={busy} spellCheck={false} /></label>
        <label>API Key<input type="password" aria-label="Agent API Key" value={apiKey} onChange={e => configure({ apiKey: e.target.value })} disabled={busy} autoComplete="off" spellCheck={false} /></label>
        <small>配置保存在当前浏览器，按登录账号隔离；新对话、切换空间和重新打开窗口都会沿用。密钥不会上传到 Concordia，只用于你配置的模型服务；公共设备使用后请清除。</small>
        <button className="agent-clear-config" type="button" disabled={busy} onClick={() => {
          try { clearPreferences(String(session.id)); setPreferences({ ...defaultPreferences }); setStorageNotice(""); }
          catch { setStorageNotice("未能清除本机配置，请检查浏览器存储权限。"); }
        }}>清除本机模型配置</button>
        <Alert message={storageNotice} />
        <label>思考模式协议
          <select aria-label="思考模式协议" disabled={busy} value={preferences.thinkingProtocol ?? "auto"}
            onChange={e => configure({ thinkingProtocol: e.target.value as ThinkingProtocol })}>
            {Object.entries(protocols).map(([id, label]) => <option value={id} key={id}>{label}</option>)}
          </select>
        </label>
        <small>在输入框下方切换思考。自动识别常用服务，其他地址默认使用 Chat Completions。若经过中转，可手动选择协议。仅展示模型公开返回的内容或摘要，本机保留，不参与压缩或跨会话引用。部分模型无法关闭推理或不提供摘要。</small>
        <label className="agent-extension-choice"><input type="checkbox" checked={vision} disabled={busy} onChange={e => configure({ vision: e.target.checked })} />模型支持图片输入（空间、历史与 MCP 原图）</label>
        <details><summary>上下文预算</summary>
          <label>模型上下文窗口（tokens）<input aria-label="模型上下文窗口" type="number" min={8192} max={1048576}
            value={preferences.contextWindowTokens ?? 32768} disabled={busy} onChange={e => configure({ contextWindowTokens: Number(e.target.value) })} /></label>
          <small>按模型实际能力填写，默认保守使用 32768。客户端估算输入并预留输出空间；长任务会自动整理，原记录与引用索引保留。</small>
        </details>
        <details className="agent-capabilities"><summary>支持的操作与限制</summary>
          <p>先选择工作空间。助手可整树查找文件、批量只读正文；只读不占编辑锁，写入前仍会拿锁并重读最新内容。支持实时协作文档的正文读取。</p>
          <p>可生成上传代码和文本、基础 Office 或二进制文件，管理文件夹和邀请，按要求移动、重命名和删除。编辑已有文件会先拿锁重读。</p>
          <p>Office 编辑源文件限 5 MiB，编辑正文限 64 KiB / 32000 字符。实时文档保存为 Yjs 更新并同步到其他连接。DOCX 复杂排版不保留，XLSX 公式不重算。</p>
          <p>正文会发送到你配置的模型服务。停止或关闭面板会中断后续处理，但不会撤销已完成的操作，也不能保证模型服务不计费。</p>
        </details>
      </section>
      <section className="agent-setting-card"><div className="agent-card-heading"><span className="agent-card-icon">✧</span><div><h4>工具与技能</h4><p>扩展工具连接和可复用的任务说明。</p></div></div>
      <AgentExtensions key={`extensions:${session.id}:${workspace?.id ?? "none"}`} value={extensions} onChange={setExtensions}
        busy={busy} onDiscovering={setDiscovering} ownerId={session.id} revision={skillRevision} />
      </section>
      <button className="primary agent-back-to-chat" type="button" onClick={() => setView("chat")}>返回对话</button>
    </div>
    <div className="agent-scroll agent-answer" hidden={view !== "chat"} ref={scroll} aria-label="Agent 输出" aria-busy={busy} tabIndex={0} onScroll={event => {
      const node = event.currentTarget;
      followTail.current = node.scrollHeight - node.scrollTop - node.clientHeight < 60;
      setAwayFromLatest(!followTail.current);
    }}>
      {!turns.length && !submittedPrompt && <div className="agent-empty">
        <span className="agent-empty-mark" aria-hidden="true">✦</span>
        <h3>从一个想法开始</h3><p>写一份文档，整理空间，<br />或接着另一个会话的思路继续。</p>
        <small>回复会逐步显示在这里。</small>
      </div>}
      <SavedConversation turns={turns} live={submittedPrompt ? { id: lastRun.current ?? "pending",
        prompt: submittedPrompt, thinking: thinkingText, answer, events, busy, status } : undefined} />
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
    <footer className="agent-composer" hidden={view !== "chat"}>
      {awayFromLatest && <button type="button" className="agent-latest" onClick={showLatest}>↓ 回到最新消息</button>}
      <p className="agent-status" role="status"><span className={busy ? "agent-status-dot is-busy" : "agent-status-dot"} />{status}</p>
      <form className="agent-form" onSubmit={event => { event.preventDefault(); void start(); }}>
        <label htmlFor="agent-question" className="agent-sr-only">希望助手做什么？</label>
        <textarea ref={promptField} id="agent-question" rows={3} maxLength={4000} value={prompt} onChange={e => setPrompt(e.target.value)} disabled={busy}
          onKeyDown={event => {
            if (event.key === "Enter" && (event.ctrlKey || event.metaKey) && !event.nativeEvent.isComposing) { event.preventDefault(); event.currentTarget.form?.requestSubmit(); }
          }} placeholder="输入你的要求，例如：帮我整理项目说明…" />
        <div className="agent-actions">
          <button type="button" className="agent-thinking-switch" aria-label="思考模式" aria-pressed={Boolean(preferences.thinking)}
            title={preferences.thinking ? "关闭思考模式" : "开启思考模式，可能增加等待时间和用量"}
            disabled={busy} onClick={() => configure({ thinking: !preferences.thinking })}>
            <svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" aria-hidden="true">
              <path d="M7 14v-1.5a6 6 0 1 1 6 0V14M7 16h6M9 18h2M10 13V9m-2-2 2 2 2-2" />
            </svg>思考<span>{preferences.thinking ? "开" : "关"}</span>
          </button>
          <span>{apiKey.trim() ? <span className="agent-shortcut">Ctrl / ⌘ + Enter 发送</span> : <button type="button" className="agent-configure" onClick={() => {
          setView("settings");
          requestAnimationFrame(() => settings.current?.querySelector<HTMLInputElement>('input[type="password"]')?.focus());
        }}>先配置模型，即可开始</button>}</span>
          {busy ? <button type="button" className="secondary" disabled={stopping} onClick={() => { controller.current?.abort(); setStopping(true); setStatus("正在停止…"); }}>{stopping ? "正在停止…" : "停止"}</button>
            : <button type="submit" className="primary" disabled={!workspace || discovering || !memory || !prompt.trim() || !apiKey.trim() || !baseUrl.trim() || !model.trim()}>发送</button>}
        </div>
      </form>
      <small className="agent-footer-note">历史保存在本机 · 停止不会撤销已完成的操作</small>
    </footer>
    <div className="agent-resize-handle" onPointerDown={floating.resize} title="拖动调整窗口大小" aria-hidden="true" />
  </aside>;
}
