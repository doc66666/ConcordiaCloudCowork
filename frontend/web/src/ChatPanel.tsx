import { useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert } from "./components";
import type { Workspace } from "./types";
import { invitationActionPath, invitationCard, recoveryCard, mergeMessages, type ChatConversation, type ChatMessage, type InvitationCardData, type RecoveryCardData } from "./chat";
import "./chat.css";

export default function ChatPanel({ workspace, onJoined }: { workspace: Workspace | null; onJoined: () => void }) {
  const [chats, setChats] = useState<ChatConversation[]>([]);
  const [selected, setSelected] = useState<ChatConversation | null>(null);
  const [email, setEmail] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [more, setMore] = useState(false);
  const [notice, setNotice] = useState("");
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function refresh() {
      if (!document.hidden) {
        try {
          const items = await api.request<ChatConversation[]>("/chat/conversations", { signal: controller.signal });
          if (!controller.signal.aborted) {
            setChats(old => [...items, ...old.filter(c => !items.some(i => i.id === c.id))]);
            setMore(items.length === 50);
          }
        } catch (e) { if (!controller.signal.aborted) setError(errorText(e)); }
      }
      if (!controller.signal.aborted) timer = setTimeout(() => void refresh(), 5000);
    }
    void refresh();
    return () => { mounted.current = false; controller.abort(); clearTimeout(timer); };
  }, []);
  async function perform(action: () => Promise<void>) {
    if (busy) return;
    setBusy(true); setError(""); setNotice("");
    try { await action(); } catch (e) { if (mounted.current) setError(errorText(e)); }
    finally { if (mounted.current) setBusy(false); }
  }
  return <main className="chat-layout">
    <aside className="chat-list">
      <h2>聊天</h2><p className="muted">文本与邀请 · 打开时自动刷新</p>
      <form onSubmit={e => { e.preventDefault(); void perform(async () => {
        const chat = await api.request<ChatConversation>("/chat/direct", json("POST", { email }));
        if (mounted.current) { setSelected(chat); setChats(items => [chat, ...items.filter(c => c.id !== chat.id)]); }
      }); }}>
        <label>对方邮箱<input type="email" required maxLength={254} value={email} onChange={e => setEmail(e.target.value)} /></label>
        <button className="primary" disabled={busy}>打开私聊</button>
      </form>
      {workspace && <section className="chat-workspace">
        <b>{workspace.name}</b>
        <button disabled={busy} onClick={() => void perform(async () => {
          const chat = await api.request<ChatConversation>(`/chat/workspaces/${workspace.id}`, { method: "POST" });
          if (mounted.current) setSelected(chat);
        })}>进入空间群聊</button>
        {["OWNER", "ADMIN"].includes(workspace.currentUserRole) && <button disabled={busy || !email.trim()} onClick={() => void perform(async () => {
          await api.request(`/workspaces/${workspace.id}/invitations`, json("POST", { email, role: "EDITOR", expiresInHours: 24 }));
          if (mounted.current) setNotice("邀请已创建，卡片由后台投递到双方私聊；对方离线也可稍后查看。");
        })}>邀请该邮箱加入空间（编辑者）</button>}
      </section>}
      <Alert message={error} />{notice && <p role="status">{notice}</p>}
      <nav aria-label="私聊列表">{chats.map(c => <button key={c.id} className={`nav-item ${selected?.id === c.id ? "active" : ""}`} onClick={() => setSelected(c)}>用户 {c.peerId}</button>)}</nav>
      {more && <button disabled={busy} onClick={() => void perform(async () => {
        const items = await api.request<ChatConversation[]>(`/chat/conversations?offset=${chats.length}`);
        if (mounted.current) { setChats(old => [...old, ...items.filter(c => !old.some(o => o.id === c.id))]); setMore(items.length === 50); }
      })}>更多会话</button>}
    </aside>
    {selected ? <Conversation key={selected.id} chat={selected} onJoined={onJoined} /> : <section className="chat-empty">通过邮箱打开私聊，或先选择左侧空间，再进入群聊。</section>}
  </main>;
}

function Conversation({ chat, onJoined }: { chat: ChatConversation; onJoined: () => void }) {
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [draft, setDraft] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [denied, setDenied] = useState(false);
  const [older, setOlder] = useState(true);
  const cursor = useRef<string | null>(null);
  const pending = useRef<{ text: string; id: string } | null>(null);
  const mounted = useRef(true);
  const base = `/chat/conversations/${chat.id}/messages`;
  useEffect(() => {
    mounted.current = true;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      let delay = 3000;
      if (!document.hidden) {
        try {
          const batch = await api.request<ChatMessage[]>(base + (cursor.current === null ? "" : `?afterSeq=${cursor.current}`), { signal: controller.signal });
          if (!controller.signal.aborted) {
            if (cursor.current === null) setOlder(batch.length === 50);
            cursor.current = batch.at(-1)?.seq ?? cursor.current ?? "0";
            setMessages(current => mergeMessages(current, batch));
            if (batch.length === 50) delay = 100; // Catch up a bounded page at a time, no overlapping requests.
          }
        } catch (e) {
          if (!controller.signal.aborted) {
            setError(errorText(e)); delay = 10000;
            if (e instanceof ApiError && [401,403,404].includes(e.status)) {
              setMessages([]); setDenied(true); return;
            }
          }
        }
      }
      if (!controller.signal.aborted) timer = setTimeout(() => void poll(), delay);
    }
    void poll();
    return () => { mounted.current = false; controller.abort(); clearTimeout(timer); };
  }, [base]);
  return <section className="chat-thread">
    <h2>{chat.kind === "DIRECT" ? `与用户 ${chat.peerId} 的私聊` : `空间 ${chat.workspaceId} 群聊`}</h2>
    <Alert message={error} />
    <div className="chat-messages" aria-live="polite">
      {older && messages.length > 0 && messages.length < 500 && !denied && <button disabled={busy} onClick={async () => {
        setBusy(true);
        try {
          const batch = await api.request<ChatMessage[]>(`${base}?beforeSeq=${messages[0].seq}`);
          if (mounted.current) { setMessages(old => mergeMessages(old, batch)); setOlder(batch.length === 50); }
        } catch (e) { if (mounted.current) setError(errorText(e)); }
        finally { if (mounted.current) setBusy(false); }
      }}>加载更早消息</button>}
      {messages.map(message => <article className="chat-message" key={message.seq}>
        <small>{message.senderId === "0" && recoveryCard(message.body) ? "系统通知" : message.senderId === api.currentUserId() ? "我" : `用户 ${message.senderId}`} · {new Date(message.createdAt).toLocaleString()}</small>
        {message.body.type === "text" && typeof message.body.text === "string"
          ? <p className="chat-text">{message.body.text}</p>
          : invitationCard(message.body)
            ? <InvitationCard data={invitationCard(message.body)!} onJoined={onJoined} />
            : message.senderId === "0" && recoveryCard(message.body)
              ? <RecoveryCard data={recoveryCard(message.body)!} />
              : <p>当前版本暂不支持此消息类型。</p>}
      </article>)}
      {denied && <p>已停止同步。请重新确认空间权限后再打开。</p>}
    </div>
    <form className="chat-compose" onSubmit={async e => {
      e.preventDefault(); if (busy || denied || !draft.trim()) return;
      setBusy(true); setError("");
      const text = draft;
      if (!pending.current || pending.current.text !== text) pending.current = { text, id: crypto.randomUUID() };
      try {
        const message = await api.request<ChatMessage>(base, json("POST", { text, clientMessageId: pending.current.id }));
        if (mounted.current) {
          setMessages(old => mergeMessages(old, [message])); setDraft(""); pending.current = null;
          // Do NOT advance the pull cursor from a POST reply: concurrent messages may precede it.
        }
      } catch (e) { if (mounted.current) setError(errorText(e)); }
      finally { if (mounted.current) setBusy(false); }
    }}>
      <textarea aria-label="消息正文" maxLength={4000} value={draft} onChange={e => setDraft(e.target.value)} disabled={busy || denied} placeholder="输入文本消息（最多 4000 字）" />
      <button className="primary" disabled={busy || denied || !draft.trim()}>发送</button>
      <small>发送失败会保留内容；原样重试不会重复保存。</small>
    </form>
  </section>;
}

function RecoveryCard({ data }: { data: RecoveryCardData }) {
  return <div className="invitation-card">
    <b>{data.status === "DEGRADED" ? "文档已降级恢复，请检查内容" : "文档自动恢复未完成"}</b>
    <p>文档 #{data.documentId}</p>
    <p>{data.status === "DEGRADED"
      ? "服务已从可用的持久化数据恢复，但可能缺少部分修改。请检查正文，并保留本地草稿。"
      : "服务暂时无法完成自动恢复。请保留本地草稿，不要清除浏览器数据，并联系空间管理员。"}</p>
    <small>恢复编号：{data.recoveryId} · 这是该次恢复的历史结果，不代表文档当前状态。</small>
  </div>;
}

function InvitationCard({ data, onJoined }: { data: InvitationCardData; onJoined: () => void }) {
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [recipient, setRecipient] = useState<string | null>(null);
  async function refresh(signal?: AbortSignal) {
    const invitation = await api.request<{ status: string; inviteeUserId: string | number }>(`/invitations/${data.invitationId}`, { signal });
    if (!signal?.aborted) { setStatus(invitation.status); setRecipient(String(invitation.inviteeUserId)); }
  }
  useEffect(() => {
    const controller = new AbortController();
    void refresh(controller.signal).catch(e => { if (!controller.signal.aborted) setError(errorText(e)); });
    return () => controller.abort();
  }, [data.invitationId]);
  const labels: Record<string,string> = { PENDING:"待处理", ACCEPTED:"已接受", DECLINED:"已拒绝", REVOKED:"已撤销", EXPIRED:"已过期" };
  return <div className="invitation-card">
    <b>邀请加入「{data.workspaceName}」</b><p>{labels[status] ?? "正在核实邀请状态…"}</p>
    {status === "PENDING" && recipient === api.currentUserId() && ["ACCEPT_INVITATION", "DECLINE_INVITATION"].map(action => <button key={action} disabled={busy} onClick={async () => {
      const path = invitationActionPath(data.invitationId, action); if (!path) return;
      setBusy(true); setError("");
      try { await api.request(path, { method: "POST" }); if (action === "ACCEPT_INVITATION") onJoined(); }
      catch (e) { setError(errorText(e)); }
      finally { try { await refresh(); } catch (e) { setError(errorText(e)); } setBusy(false); }
    }}>{action === "ACCEPT_INVITATION" ? "接受邀请" : "拒绝邀请"}</button>)}
    <button disabled={busy} onClick={() => { setError(""); void refresh().catch(e => setError(errorText(e))); }}>刷新状态</button>
    <Alert message={error} />
  </div>;
}
