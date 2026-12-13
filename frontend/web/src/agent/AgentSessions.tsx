import { useEffect, useRef, useState } from "react";
import { agentHistory, originalText, withAgentSessionLock, type AgentSession, type HistoryTurn, type DisplayTurn } from "./history";
import type { MemoryOptions } from "./memory";

export default function AgentSessions({ ownerId, workspaceId, disabled, revision, onReady, onSwitch, onHistory, expanded = false }: {
  expanded?: boolean;
  ownerId: number; workspaceId: number | null; disabled: boolean; revision: number;
  onReady: (memory: MemoryOptions | null) => void; onSwitch: () => void;
  onHistory?: (turns: DisplayTurn[]) => void;
}) {
  const [sessions, setSessions] = useState<AgentSession[]>([]);
  const [active, setActive] = useState<AgentSession | null>(null);
  const [turns, setTurns] = useState<HistoryTurn[]>([]);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [compact, setCompact] = useState(false);
  const selectedId = useRef<string | null>(null);
  const requestId = useRef(0);
  const alive = useRef(true);
  const callbacks = useRef({ onReady, onSwitch, onHistory }); callbacks.current = { onReady, onSwitch, onHistory };
  const blocked = disabled || loading;
  const sources = [...sessions.filter(s => s.id !== active?.id),
    ...[...new Set([...(active?.allowedSessionIds ?? []), ...(active?.references.map(r => r.sourceSessionId) ?? [])])]
      .filter(id => !sessions.some(s => s.id === id)).map(id => ({
      id, title: (active?.references.find(r => r.sourceSessionId === id)?.sourceTitle ?? "来源会话") + "（已删除）",
      workspaceId, updatedAt: 0,
    }))];

  async function load(id = selectedId.current) {
    const request = ++requestId.current;
    setLoading(true); setError(""); callbacks.current.onReady(null);
    try {
      let all = await agentHistory.list(ownerId);
      let current = all.find(s => s.id === id && s.workspaceId === workspaceId)
        ?? all.find(s => s.workspaceId === workspaceId);
      if (!current) { current = await agentHistory.create(ownerId, workspaceId); all = [current, ...all]; }
      const history = await agentHistory.conversation(ownerId, current.id);
      if (!alive.current || request !== requestId.current) return;
      selectedId.current = current.id; setSessions(all); setActive(current); setTurns(history); setLoading(false);
      callbacks.current.onHistory?.(history);
    } catch (failure) {
      if (!alive.current || request !== requestId.current) return;
      setError(failure instanceof Error ? failure.message : "无法读取本地会话。"); setLoading(false); setActive(null);
    }
  }
  useEffect(() => {
    alive.current = true; void load();
    return () => { alive.current = false; requestId.current++; };
  }, [ownerId, workspaceId]);
  useEffect(() => { if (revision) { setCompact(false); void load(); } }, [revision]);
  useEffect(() => {
    callbacks.current.onReady(active && !loading ? { sessionId: active.id, allowedSessionIds: active.allowedSessionIds, compact } : null);
  }, [active, compact, loading]);

  async function mutate(action: (current: AgentSession) => Promise<unknown>, switchView = false) {
    if (!active || blocked) return;
    setLoading(true); callbacks.current.onReady(null); setError("");
    try {
      await withAgentSessionLock(ownerId, active.id, () => action(active));
      if (!alive.current) return;
      if (switchView) callbacks.current.onSwitch();
      await load();
    } catch (failure) {
      if (alive.current) { setActive(active); setError(failure instanceof Error ? failure.message : "会话更新失败。"); setLoading(false); }
    }
  }

  return <section className="agent-sessions" aria-label="Agent 会话管理">
    <div className="agent-session-toolbar"><label><span className="agent-sr-only">当前会话</span><select aria-label="当前 Agent 会话" value={active?.id ?? ""} disabled={blocked} onChange={event => {
      callbacks.current.onSwitch(); setCompact(false); void load(event.target.value);
    }}>
      {!active && <option value="">正在读取…</option>}
      {sessions.filter(s => s.workspaceId === workspaceId).map(s => <option key={s.id} value={s.id}>{s.title}</option>)}
    </select></label>
      <button type="button" disabled={blocked} onClick={() => void mutate(async () => {
        selectedId.current = (await agentHistory.create(ownerId, workspaceId)).id; setCompact(false);
      }, true)}>新建会话</button>
    </div>
    {error && <p role="alert">{error} <button type="button" onClick={() => void load()}>重试</button></p>}
    <div className="agent-session-management" hidden={!expanded}>
    <section className="agent-history-details agent-setting-card">
      <h3>引用其他会话 <span className="agent-count">{active?.allowedSessionIds.length ?? 0} / 8</span></h3>
      <p>选择允许读取的会话，最多 8 个。助手每次浏览最多 5 轮问答，只保留有用引用，工具细节按需展开。</p>
      {sources.map(s => <label className="agent-session-choice" data-session-id={s.id} key={s.id}>
        <input type="checkbox" disabled={blocked || (!active?.allowedSessionIds.includes(s.id) && (active?.allowedSessionIds.length ?? 0) >= 8)}
          checked={active?.allowedSessionIds.includes(s.id) ?? false}
          onChange={event => {
            const checked = event.target.checked;
            if (active) setActive({ ...active, allowedSessionIds: checked ? [...active.allowedSessionIds, s.id] : active.allowedSessionIds.filter(id => id !== s.id) });
            void mutate(current => agentHistory.update(ownerId, current.id, { allowedSessionIds: checked
              ? [...current.allowedSessionIds, s.id] : current.allowedSessionIds.filter(id => id !== s.id) }));
          }} />
        <span>{s.title}<small>{s.updatedAt ? `${s.workspaceId === workspaceId ? "当前空间" : "其他空间"} · ${new Date(s.updatedAt).toLocaleString()}` : "已有原文引用仍可查看；可取消选择此来源"}</small></span>
      </label>)}
      {!sources.length && <p>新建另一个会话后，可在这里引用已有会话。</p>}
    </section>
    <section className="agent-history-details agent-setting-card">
      <h3>当前会话</h3><p className="agent-session-stats"><span>{turns.length} 轮对话</span><span>{active?.references.length ?? 0} 条原文引用</span></p>
      <div className="agent-actions">
        <button type="button" disabled={blocked} onClick={() => void load()}>刷新列表</button>
        <button type="button" disabled={blocked || !active} onClick={() => {
          if (!window.confirm("删除这个本地会话？其他会话已选取的原文引用仍会保留。")) return;
          void mutate(async current => { await agentHistory.remove(ownerId, current.id); selectedId.current = null; }, true);
        }}>删除会话</button>
      </div>
      {active?.summary && <details><summary>历史摘要（派生资料）</summary><pre>{active.summary}</pre></details>}
      {active?.references.map(ref => <details key={ref.id}>
        <summary>{ref.sourceTitle} · {ref.mode === "original" ? "保留原文" : ref.mode === "summary" ? "使用摘要" : "仅保留索引"}
          {!active.allowedSessionIds.includes(ref.sourceSessionId) ? " · 未启用来源" : ""}</summary>
        <small>来源会话：{ref.sourceSessionId}<br />消息：{ref.message.id} · {ref.message.role}<br />引用原因：{ref.reason}</small>
        {ref.summary && <p>引用摘要：{ref.summary}</p>}
        <pre>{originalText(ref.message)}</pre>
        {ref.turnSnapshot && <details><summary>完整问答与工具输出快照（按需查看）</summary>
          {ref.turnSnapshot.messages.map(message => <div key={message.id}><strong>{message.role} {message.name ?? ""}</strong><pre>{originalText(message)}</pre></div>)}
        </details>}
        <button type="button" disabled={blocked} onClick={() => void mutate(current => agentHistory.update(ownerId, current.id,
          { references: current.references.filter(r => r.id !== ref.id) }))}>移除这条引用</button>
      </details>)}
      <details><summary>原始执行记录</summary>{turns.map(turn => <details key={turn.id} className="agent-history-turn">
        <summary>{turn.messages[0]?.content.slice(0, 50)} · {({ running: "执行中或意外中断", completed: "已结束", cancelled: "已停止", failed: "未完成", interrupted: "意外中断" })[turn.status]}</summary>
        {turn.messages.map(message => <div key={message.id}><strong>{message.role === "user" ? "你" : message.role === "assistant" ? "助手" : "工具"}{message.name ? ` · ${message.name}` : ""}</strong><pre>{originalText(message)}</pre></div>)}
        {turn.partialAnswer && <p>未完成的流式回复：{turn.partialAnswer}</p>}
      </details>)}</details>
    <label className="agent-session-choice"><input type="checkbox" checked={compact} disabled={blocked} onChange={e => setCompact(e.target.checked)} />下次执行前整理历史与引用</label>
    <small>会话仅保存在此浏览器，刷新后可恢复；较长历史自动整理。清理站点数据会删除历史，文件草稿仍需自行下载。</small>
    </section>
    </div>
  </section>;
}
