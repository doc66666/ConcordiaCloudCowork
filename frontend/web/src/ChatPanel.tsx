import {
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert, Icon } from "./components";
import type { Workspace } from "./types";
import {
  invitationActionPath,
  invitationCard,
  recoveryCard,
  mergeMessages,
  type ChatConversation,
  type ChatMessage,
  type InvitationCardData,
  type RecoveryCardData,
} from "./chat";
import "./chat.css";
import { ChatDrafts } from "./chatDrafts";
import InviteMember from "./InviteMember";
import { personLabel } from "./people";

export default function ChatPanel({
  workspace,
  onJoined,
  drafts: suppliedDrafts,
}: {
  drafts?: ChatDrafts;
  workspace: Workspace | null;
  onJoined: () => void;
}) {
  const [localDrafts] = useState(() => new ChatDrafts());
  const drafts = suppliedDrafts ?? localDrafts;
  const [chats, setChats] = useState<ChatConversation[]>([]);
  const [selected, setSelected] = useState<ChatConversation | null>(
    drafts.selected,
  );
  const select = (chat: ChatConversation | null) => {
    drafts.selected = chat;
    setSelected(chat);
  };
  const [loading, setLoading] = useState(true);
  const [syncError, setSyncError] = useState("");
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
          const items = await api.request<ChatConversation[]>(
            "/chat/conversations",
            { signal: controller.signal },
          );
          if (!controller.signal.aborted) {
            setChats((old) => [
              ...items,
              ...old.filter((c) => !items.some((i) => i.id === c.id)),
            ]);
            setMore(items.length === 50);
            setSyncError("");
          }
        } catch (e) {
          if (!controller.signal.aborted) setSyncError(errorText(e));
        }
      }
      if (!controller.signal.aborted) {
        setLoading(false);
        timer = setTimeout(() => void refresh(), 5000);
      }
    }
    void refresh();
    return () => {
      mounted.current = false;
      controller.abort();
      clearTimeout(timer);
    };
  }, []);
  async function perform(action: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      await action();
    } catch (e) {
      if (mounted.current) setError(errorText(e));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }
  return (
    <main className={`chat-layout ${selected ? "has-conversation" : ""}`}>
      <aside className="chat-list">
        <div className="chat-section-title">
          <span className="chat-section-icon">
            <Icon name="chat" size={21} />
          </span>
          <h2>消息</h2>
        </div>
        <p className="muted">私聊、空间讨论与邀请卡片</p>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void perform(async () => {
              const chat = await api.request<ChatConversation>(
                "/chat/direct",
                json("POST", { email }),
              );
              if (mounted.current) {
                select(chat);
                setChats((items) => [
                  chat,
                  ...items.filter((c) => c.id !== chat.id),
                ]);
              }
            });
          }}
        >
          <label>
            发起私聊
            <input
              type="email"
              required
              maxLength={254}
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              placeholder="输入对方邮箱"
            />
          </label>
          <button className="secondary" disabled={busy}>
            开始聊天
          </button>
        </form>
        {workspace && (
          <section className="chat-workspace">
            <b>{workspace.name}</b>
            <button
              disabled={busy}
              onClick={() =>
                void perform(async () => {
                  const chat = await api.request<ChatConversation>(
                    `/chat/workspaces/${workspace.id}`,
                    { method: "POST" },
                  );
                  if (mounted.current) select(chat);
                })
              }
            >
              进入空间群聊
            </button>
            <InviteMember workspace={workspace} />
          </section>
        )}
        <Alert message={error || syncError} />
        {syncError && (
          <p className="muted">连接恢复后会自动重试，已有会话仍可查看。</p>
        )}
        {loading && <p role="status">正在加载会话…</p>}
        {!loading && !chats.length && !syncError && (
          <p className="muted">还没有私聊，输入邮箱开始交流。</p>
        )}
        {notice && <p role="status">{notice}</p>}
        <nav aria-label="私聊列表">
          {chats.map((c) => (
            <button
              key={c.id}
              className={`nav-item ${selected?.id === c.id ? "active" : ""}`}
              onClick={() => select(c)}
              aria-label={personLabel(c.peer)}
              title={personLabel(c.peer)}
            >
              <span className="avatar">
                {c.peer?.displayName?.slice(0, 1) || "聊"}
              </span>
              <span className="chat-peer-label">
                <strong>{c.peer?.displayName || "协作成员"}</strong>
                <small>{c.peer?.email || "成员资料暂不可用"}</small>
              </span>
            </button>
          ))}
        </nav>
        {more && (
          <button
            disabled={busy}
            onClick={() =>
              void perform(async () => {
                const items = await api.request<ChatConversation[]>(
                  `/chat/conversations?offset=${chats.length}`,
                );
                if (mounted.current) {
                  setChats((old) => [
                    ...old,
                    ...items.filter((c) => !old.some((o) => o.id === c.id)),
                  ]);
                  setMore(items.length === 50);
                }
              })
            }
          >
            更多会话
          </button>
        )}
      </aside>
      {selected ? (
        <Conversation
          key={selected.id}
          chat={chats.find((c) => c.id === selected.id) ?? selected}
          onJoined={onJoined}
          drafts={drafts}
          onBack={() => select(null)}
        />
      ) : (
        <section className="chat-empty">
          <div className="chat-empty-art" aria-hidden="true">
            <Icon name="chat" size={42} />
            <span>
              <Icon name="people" size={22} />
            </span>
          </div>
          <span className="eyebrow">BETTER, TOGETHER</span>
          <h2>从一次对话开始</h2>
          <p>通过邮箱打开私聊，或选择一个空间，和团队一起讨论。</p>
          <small>空间邀请也会送达这里，接受后即可开始协作。</small>
        </section>
      )}
    </main>
  );
}

function Conversation({
  chat,
  onJoined,
  drafts,
  onBack,
}: {
  drafts: ChatDrafts;
  onBack: () => void;
  chat: ChatConversation;
  onJoined: () => void;
}) {
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const draftState = useSyncExternalStore(drafts.subscribe, () =>
    drafts.get(chat.id),
  );
  const draft = draftState.text;
  const [loaded, setLoaded] = useState(false);
  const [syncError, setSyncError] = useState("");
  const historyScroll = useRef<{ height: number; top: number } | null>(null);
  const [atLatest, setAtLatest] = useState(true);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [denied, setDenied] = useState(false);
  const [older, setOlder] = useState(true);
  const cursor = useRef<string | null>(null);
  const mounted = useRef(true);
  const base = `/chat/conversations/${chat.id}/messages`;
  const messageList = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  useLayoutEffect(() => {
    const list = messageList.current;
    if (!list) return;
    if (historyScroll.current) {
      list.scrollTop =
        historyScroll.current.top +
        list.scrollHeight -
        historyScroll.current.height;
      historyScroll.current = null;
    } else if (followLatest.current) list.scrollTop = list.scrollHeight;
  }, [messages]);
  useEffect(() => {
    mounted.current = true;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      let delay = 3000;
      if (!document.hidden) {
        try {
          const batch = await api.request<ChatMessage[]>(
            base +
              (cursor.current === null ? "" : `?afterSeq=${cursor.current}`),
            { signal: controller.signal },
          );
          if (!controller.signal.aborted) {
            setLoaded(true);
            setSyncError("");
            if (cursor.current === null) setOlder(batch.length === 50);
            cursor.current = batch.at(-1)?.seq ?? cursor.current ?? "0";
            setMessages((current) => mergeMessages(current, batch));
            if (batch.length === 50) delay = 100; // Catch up a bounded page at a time, no overlapping requests.
          }
        } catch (e) {
          if (!controller.signal.aborted) {
            setSyncError(errorText(e));
            setLoaded(true);
            delay = 10000;
            if (e instanceof ApiError && [401, 403, 404].includes(e.status)) {
              setMessages([]);
              setDenied(true);
              return;
            }
          }
        }
      }
      if (!controller.signal.aborted)
        timer = setTimeout(() => void poll(), delay);
    }
    void poll();
    return () => {
      mounted.current = false;
      controller.abort();
      clearTimeout(timer);
    };
  }, [base]);
  return (
    <section className="chat-thread">
      <header className="chat-thread-header">
        <button className="chat-back secondary" onClick={onBack}>
          ← 返回会话
        </button>
        <div className="chat-title-row">
          <span className="avatar thread-avatar" aria-hidden="true">
            {chat.kind === "DIRECT" ? (
              chat.peer?.displayName?.slice(0, 1) || "聊"
            ) : (
              <Icon name="people" size={22} />
            )}
          </span>
          <div>
            <h2
              aria-label={
                chat.kind === "DIRECT" ? personLabel(chat.peer) : "空间群聊"
              }
            >
              {chat.kind === "DIRECT"
                ? chat.peer?.displayName || "协作成员"
                : "空间群聊"}
            </h2>
            <small>
              {chat.kind === "DIRECT"
                ? chat.peer?.email || "成员资料暂不可用"
                : "属于整个团队的讨论空间"}
            </small>
          </div>
          <span className="thread-kind">
            {chat.kind === "DIRECT" ? "私聊" : "空间讨论"}
          </span>
        </div>
      </header>
      <Alert message={error || draftState.error || syncError} />
      <div
        className="chat-messages"
        aria-live="polite"
        ref={messageList}
        onScroll={(e) => {
          const list = e.currentTarget;
          followLatest.current =
            list.scrollHeight - list.scrollTop - list.clientHeight < 80;
          setAtLatest(followLatest.current);
        }}
      >
        {!loaded && (
          <p className="muted" role="status">
            正在加载消息…
          </p>
        )}
        {loaded && !messages.length && !syncError && !denied && (
          <p className="chat-start">会话已准备好，发送第一条消息吧。</p>
        )}
        {older && messages.length > 0 && messages.length < 500 && !denied && (
          <button
            disabled={busy}
            onClick={async () => {
              followLatest.current = false;
              setBusy(true);
              try {
                const batch = await api.request<ChatMessage[]>(
                  `${base}?beforeSeq=${messages[0].seq}`,
                );
                if (mounted.current) {
                  const list = messageList.current;
                  if (list)
                    historyScroll.current = {
                      height: list.scrollHeight,
                      top: list.scrollTop,
                    };
                  setMessages((old) => mergeMessages(old, batch));
                  setOlder(batch.length === 50);
                }
              } catch (e) {
                if (mounted.current) setError(errorText(e));
              } finally {
                if (mounted.current) setBusy(false);
              }
            }}
          >
            加载更早消息
          </button>
        )}
        {messages.map((message) => (
          <article
            className={`chat-message ${message.senderId === api.currentUserId() ? "mine" : ""}`}
            key={message.seq}
          >
            <small>
              {message.senderId === "0" && recoveryCard(message.body)
                ? "系统通知"
                : message.senderId === api.currentUserId()
                  ? "我"
                  : personLabel(
                      message.author ??
                        (chat.peerId === message.senderId ? chat.peer : null),
                    )}{" "}
              <time
                dateTime={message.createdAt}
                title={new Date(message.createdAt).toLocaleString()}
              >
                {" "}
                ·{" "}
                {new Date(message.createdAt).toLocaleString([], {
                  month: "numeric",
                  day: "numeric",
                  hour: "2-digit",
                  minute: "2-digit",
                })}
              </time>
            </small>
            {message.body.type === "text" &&
            typeof message.body.text === "string" ? (
              <p className="chat-text">{message.body.text}</p>
            ) : invitationCard(message.body) ? (
              <InvitationCard
                data={invitationCard(message.body)!}
                onJoined={onJoined}
              />
            ) : message.senderId === "0" && recoveryCard(message.body) ? (
              <RecoveryCard data={recoveryCard(message.body)!} />
            ) : (
              <p>当前版本暂不支持此消息类型。</p>
            )}
          </article>
        ))}
        {denied && <p>已停止同步。请重新确认空间权限后再打开。</p>}
      </div>
      {!atLatest && (
        <button
          className="latest-messages secondary"
          onClick={() => {
            followLatest.current = true;
            setAtLatest(true);
            if (messageList.current)
              messageList.current.scrollTop = messageList.current.scrollHeight;
          }}
        >
          ↓ 回到最新消息
        </button>
      )}
      <form
        className="chat-compose"
        onSubmit={async (e) => {
          e.preventDefault();
          if (busy || denied || !draft.trim()) return;
          const attempt = drafts.begin(chat.id);
          if (!attempt) return;
          setError("");
          const text = attempt.text;
          try {
            const message = await api.request<ChatMessage>(
              base,
              json("POST", { text, clientMessageId: attempt.pendingId }),
            );
            drafts.finish(chat.id, attempt.pendingId);
            if (mounted.current) {
              followLatest.current = true;
              setMessages((old) => mergeMessages(old, [message]));
              // Do NOT advance the pull cursor from a POST reply: concurrent messages may precede it.
            }
          } catch (e) {
            drafts.finish(chat.id, attempt.pendingId, errorText(e));
          }
        }}
      >
        <textarea
          aria-label="消息正文"
          maxLength={4000}
          value={draft}
          onChange={(e) => drafts.edit(chat.id, e.target.value)}
          onKeyDown={(e) => {
            if (
              (e.ctrlKey || e.metaKey) &&
              e.key === "Enter" &&
              !e.nativeEvent.isComposing
            ) {
              e.preventDefault();
              e.currentTarget.form?.requestSubmit();
            }
          }}
          disabled={busy || draftState.sending || denied}
          placeholder="输入文本消息（最多 4000 字）"
        />
        <button
          className="primary"
          disabled={busy || draftState.sending || denied || !draft.trim()}
        >
          {draftState.sending ? "发送中…" : "发送"}
          <Icon name="arrow" size={15} />
        </button>
        <small>
          Ctrl / ⌘ + Enter 发送 · {draft.length}/4000
          <br />
          草稿在本次登录内保留；失败后原样重试不会重复保存。
        </small>
      </form>
    </section>
  );
}

function RecoveryCard({ data }: { data: RecoveryCardData }) {
  return (
    <div className="invitation-card">
      <b>
        {data.status === "DEGRADED"
          ? "文档已降级恢复，请检查内容"
          : "文档自动恢复未完成"}
      </b>
      <p>文档 #{data.documentId}</p>
      <p>
        {data.status === "DEGRADED"
          ? "服务已从可用的持久化数据恢复，但可能缺少部分修改。请检查正文，并保留本地草稿。"
          : "服务暂时无法完成自动恢复。请保留本地草稿，不要清除浏览器数据，并联系空间管理员。"}
      </p>
      <small>
        恢复编号：{data.recoveryId} ·
        这是该次恢复的历史结果，不代表文档当前状态。
      </small>
    </div>
  );
}

function InvitationCard({
  data,
  onJoined,
}: {
  data: InvitationCardData;
  onJoined: () => void;
}) {
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [recipient, setRecipient] = useState<string | null>(null);
  async function refresh(signal?: AbortSignal) {
    const invitation = await api.request<{
      status: string;
      inviteeUserId: string | number;
    }>(`/invitations/${data.invitationId}`, { signal });
    if (!signal?.aborted) {
      setStatus(invitation.status);
      setRecipient(String(invitation.inviteeUserId));
    }
  }
  useEffect(() => {
    const controller = new AbortController();
    void refresh(controller.signal).catch((e) => {
      if (!controller.signal.aborted) setError(errorText(e));
    });
    return () => controller.abort();
  }, [data.invitationId]);
  const labels: Record<string, string> = {
    PENDING: "待处理",
    ACCEPTED: "已接受",
    DECLINED: "已拒绝",
    REVOKED: "已撤销",
    EXPIRED: "已过期",
  };
  return (
    <div className="invitation-card">
      <b>邀请加入「{data.workspaceName}」</b>
      <p>{labels[status] ?? "正在核实邀请状态…"}</p>
      {status === "PENDING" &&
        recipient === api.currentUserId() &&
        ["ACCEPT_INVITATION", "DECLINE_INVITATION"].map((action) => (
          <button
            key={action}
            disabled={busy}
            onClick={async () => {
              const path = invitationActionPath(data.invitationId, action);
              if (!path) return;
              setBusy(true);
              setError("");
              try {
                await api.request(path, { method: "POST" });
                if (action === "ACCEPT_INVITATION") onJoined();
              } catch (e) {
                setError(errorText(e));
              } finally {
                try {
                  await refresh();
                } catch (e) {
                  setError(errorText(e));
                }
                setBusy(false);
              }
            }}
          >
            {action === "ACCEPT_INVITATION" ? "接受邀请" : "拒绝邀请"}
          </button>
        ))}
      <button
        disabled={busy}
        onClick={() => {
          setError("");
          void refresh().catch((e) => setError(errorText(e)));
        }}
      >
        刷新状态
      </button>
      <Alert message={error} />
    </div>
  );
}
