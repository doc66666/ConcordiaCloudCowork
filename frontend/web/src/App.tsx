import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import type { Session, Workspace } from "./types";
import { Alert, Icon, Logo, Modal } from "./components";
import Dashboard from "./Dashboard";
import Login from "./Login";
import ChatPanel from "./ChatPanel";
import MemberPanel from "./MemberPanel";
import { ChatDrafts } from "./chatDrafts";
import LocalDrafts from "./file-editing/LocalDrafts";
const FileBrowser = lazy(() => import("./FileBrowser"));
const AgentPanel = lazy(() => import("./agent/AgentPanel"));

export default function App() {
  const [session, setSession] = useState<Session | null>(null);
  const [booting, setBooting] = useState(true);
  const [error, setError] = useState("");
  useEffect(() => {
    api.onSession = setSession;
    void api
      .refresh()
      .catch((e) => {
        if (!(e instanceof ApiError) || ![400, 401, 403].includes(e.status))
          setError(errorText(e));
      })
      .finally(() => setBooting(false));
    return () => {
      api.onSession = () => {};
    };
  }, []);
  if (booting)
    return (
      <main className="boot">
        <Logo />
        <p>正在连接你的协作空间…</p>
      </main>
    );
  return session ? (
    <WorkspaceApp
      key={`${session.id}:${session.sessionId ?? "legacy"}`}
      session={session}
    />
  ) : (
    <Login initialError={error} />
  );
}

function WorkspaceApp({ session }: { session: Session }) {
  const [agentOpen, setAgentOpen] = useState(false);
  const [membersOpen, setMembersOpen] = useState(false);
  const [chatOpen, setChatOpen] = useState(false);
  const [spaces, setSpaces] = useState<Workspace[]>([]);
  const [selected, setSelected] = useState<Workspace | null>(null);
  const [loading, setLoading] = useState(true);
  const [hasMore, setHasMore] = useState(false);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const changed = () => setRevision((value) => value + 1);
    window.addEventListener("concordia:business-changed", changed);
    return () =>
      window.removeEventListener("concordia:business-changed", changed);
  }, []);
  const [error, setError] = useState("");
  const [creating, setCreating] = useState(false);
  const [loggingOut, setLoggingOut] = useState(false);
  const openRequest = useRef(0);
  const unsaved = useRef(false);
  const agentPending = useRef(false);
  const closeAgent = () => {
    if (
      agentPending.current &&
      !window.confirm(
        "助手仍在运行或有未确认保存的草稿。关闭将停止任务并清除草稿；建议先停止并下载。仍要关闭？",
      )
    )
      return;
    setAgentOpen(false);
  };
  const [drafts] = useState(() => new ChatDrafts());
  const [sidebarOpen, setSidebarOpen] = useState(() => window.innerWidth > 760);
  const [mobile, setMobile] = useState(() => window.innerWidth <= 760);
  const navToggle = useRef<HTMLButtonElement>(null);
  const navClose = useRef<HTMLButtonElement>(null);
  const [opening, setOpening] = useState<number | null>(null);
  const [online, setOnline] = useState(navigator.onLine);
  const leaveSpace = () =>
    (!unsaved.current && !agentPending.current) ||
    window.confirm(
      "文档或助手仍有未完成的任务/修改。离开空间会关闭编辑器和当前助手任务，建议先保存或下载草稿。仍然离开？",
    );
  const beginCreate = () => {
    if (leaveSpace()) setCreating(true);
  };
  const dismissMobileNav = () => {
    if (window.innerWidth <= 760) setSidebarOpen(false);
  };
  useEffect(() => {
    const resize = () => setMobile(window.innerWidth <= 760);
    window.addEventListener("resize", resize);
    return () => window.removeEventListener("resize", resize);
  }, []);
  useEffect(() => {
    if (!mobile || !sidebarOpen) return;
    navClose.current?.focus();
    const escape = (event: KeyboardEvent) => {
      if (event.key === "Escape") setSidebarOpen(false);
    };
    window.addEventListener("keydown", escape);
    return () => {
      window.removeEventListener("keydown", escape);
      navToggle.current?.focus();
    };
  }, [mobile, sidebarOpen]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (unsaved.current || drafts.hasDrafts() || agentPending.current) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    const network = () => setOnline(navigator.onLine);
    window.addEventListener("beforeunload", warn);
    window.addEventListener("online", network);
    window.addEventListener("offline", network);
    return () => {
      window.removeEventListener("beforeunload", warn);
      window.removeEventListener("online", network);
      window.removeEventListener("offline", network);
    };
  }, [drafts]);
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError("");
    api
      .request<Workspace[]>("/workspaces?limit=50&offset=0", {
        signal: controller.signal,
      })
      .then((items) => {
        setSpaces(items);
        setHasMore(items.length === 50);
      })
      .catch((e) => {
        if (!controller.signal.aborted) setError(errorText(e));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [revision]);
  async function loadMore() {
    setLoading(true);
    setError("");
    try {
      const items = await api.request<Workspace[]>(
        `/workspaces?limit=50&offset=${spaces.length}`,
      );
      setSpaces([
        ...spaces,
        ...items.filter((item) => !spaces.some((s) => s.id === item.id)),
      ]);
      setHasMore(items.length === 50);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setLoading(false);
    }
  }
  async function open(space: Workspace) {
    if (space.id !== selected?.id && !leaveSpace()) return;
    const request = ++openRequest.current;
    setOpening(space.id);
    setError("");
    try {
      const current = await api.request<Workspace>(`/workspaces/${space.id}`);
      if (request === openRequest.current) {
        setSelected(current);
        dismissMobileNav();
        setChatOpen(false);
        setMembersOpen(false);
      }
    } catch (e) {
      if (request === openRequest.current) setError(errorText(e));
    } finally {
      if (request === openRequest.current) setOpening(null);
    }
  }
  return (
    <div
      className={`app-shell ${sidebarOpen ? "navigation-open" : "navigation-closed"}`}
    >
      {sidebarOpen && (
        <button
          className="navigation-backdrop"
          aria-label="收起导航"
          onClick={() => setSidebarOpen(false)}
        />
      )}
      <aside
        id="workspace-navigation"
        className="sidebar"
        hidden={!sidebarOpen}
      >
        <Logo />
        <button
          ref={navClose}
          className="icon-button navigation-close"
          aria-label="关闭导航菜单"
          onClick={() => setSidebarOpen(false)}
        >
          <Icon name="close" />
        </button>
        <span className="edition">工作台</span>
        <button
          className={`nav-item ${!selected && !chatOpen ? "active" : ""}`}
          onClick={() => {
            if (!leaveSpace()) return;
            openRequest.current++;
            setOpening(null);
            dismissMobileNav();
            setSelected(null);
            setChatOpen(false);
            setMembersOpen(false);
          }}
        >
          <Icon name="grid" />
          全部空间
        </button>
        <button
          className={`nav-item ${chatOpen ? "active" : ""}`}
          onClick={() => {
            openRequest.current++;
            setOpening(null);
            dismissMobileNav();
            setChatOpen(true);
            setMembersOpen(false);
          }}
        >
          <Icon name="chat" />
          聊天与邀请
        </button>
        {selected && (
          <>
            <button
              className={`nav-item ${!membersOpen && !chatOpen ? "active" : ""}`}
              onClick={() => void open(selected)}
            >
              <Icon name="folder" />
              空间文件
            </button>
            <button
              className={`nav-item ${membersOpen ? "active" : ""}`}
              onClick={() => {
                openRequest.current++;
                setOpening(null);
                dismissMobileNav();
                setMembersOpen(true);
                setChatOpen(false);
              }}
            >
              <Icon name="people" />
              成员与权限
            </button>
          </>
        )}
        <div className="nav-section">
          <span>我的协作空间</span>
          <button
            className="icon-button"
            aria-label="新建空间"
            onClick={beginCreate}
          >
            <Icon name="plus" size={16} />
          </button>
        </div>
        <nav className="space-nav" aria-label="空间导航">
          {spaces.map((space) => (
            <button
              key={space.id}
              className={`nav-item ${selected?.id === space.id ? "active" : ""}`}
              onClick={() => void open(space)}
            >
              <span className="space-initial">{space.name.slice(0, 1)}</span>
              <span className="ellipsis">{space.name}</span>
            </button>
          ))}
          {!loading && !spaces.length && (
            <p className="nav-empty">尚未加入空间</p>
          )}
        </nav>
        <div className="sidebar-bottom">
          <div className="user-row">
            <span className="avatar">
              {(session.displayName || session.email).slice(0, 1).toUpperCase()}
            </span>
            <div className="user-info">
              <b>{session.displayName || "协作成员"}</b>
              <small>{session.email}</small>
            </div>
            <button
              aria-label="退出登录"
              title="退出登录"
              className="icon-button"
              disabled={loggingOut}
              onClick={async () => {
                if (!leaveSpace()) return;
                if (
                  drafts.hasDrafts() &&
                  !window.confirm(
                    "还有未发送的聊天草稿，退出登录后会清除。确定退出？",
                  )
                )
                  return;
                setLoggingOut(true);
                try {
                  await api.logout();
                } catch (e) {
                  setError(errorText(e));
                  setLoggingOut(false);
                }
              }}
            >
              <Icon name="logout" size={17} />
            </button>
          </div>
        </div>
      </aside>
      <div className="main-shell" inert={mobile && sidebarOpen}>
        <header className="topbar">
          <button
            ref={navToggle}
            className="icon-button navigation-toggle"
            aria-label={sidebarOpen ? "收起侧边导航" : "展开侧边导航"}
            aria-expanded={sidebarOpen}
            aria-controls="workspace-navigation"
            onClick={() => setSidebarOpen((v) => !v)}
          >
            <Icon name="menu" />
          </button>
          <span className="topbar-location">
            工作台 <Icon name="arrow" size={13} />{" "}
            {chatOpen
              ? "聊天与邀请"
              : membersOpen
                ? "成员与权限"
                : (selected?.name ?? "全部空间")}
          </span>
          <span
            className={`connection ${online ? "" : "offline"}`}
            role="status"
          >
            <span className="status-dot" />
            {opening
              ? "正在打开空间…"
              : online
                ? "在线"
                : "网络离线 · 请保留草稿"}
          </span>
          <button
            className="secondary agent-toggle"
            aria-expanded={agentOpen}
            aria-controls="agent-panel"
            onClick={() => (agentOpen ? closeAgent() : setAgentOpen(true))}
          >
            <Icon name="sparkles" size={17} />
            空间助手
          </button>
        </header>
        <div className="global-error">
          <Alert message={error} />
          <LocalDrafts ownerId={String(session.id)} />
        </div>
        {selected && (
          <div className="workspace-view" hidden={chatOpen || membersOpen}>
            <Suspense
              fallback={
                <p className="loading" role="status">
                  正在加载文件区…
                </p>
              }
            >
              <FileBrowser
                key={selected.id}
                workspace={selected}
                visible={!chatOpen && !membersOpen}
                onDirtyChange={(value) => {
                  unsaved.current = value;
                }}
              />
            </Suspense>
          </div>
        )}
        {membersOpen && selected ? (
          <MemberPanel
            key={selected.id}
            workspace={selected}
            onWorkspace={(current) => {
              setSelected(current);
              setSpaces((old) =>
                old.map((s) => (s.id === current.id ? current : s)),
              );
            }}
            onAccessLost={() => {
              setSelected(null);
              setMembersOpen(false);
              setRevision((v) => v + 1);
              setError("空间不存在或你已被移出，请重新确认权限。");
            }}
          />
        ) : chatOpen ? (
          <ChatPanel
            drafts={drafts}
            workspace={selected}
            onJoined={() => setRevision((value) => value + 1)}
          />
        ) : selected ? null : (
          <Dashboard
            spaces={spaces}
            loading={loading}
            hasMore={hasMore}
            beginCreate={beginCreate}
            open={open}
            refresh={() => setRevision((v) => v + 1)}
            loadMore={loadMore}
          />
        )}
      </div>
      {agentOpen && (
        <Suspense fallback={<p role="status">正在加载空间助手…</p>}>
          <AgentPanel
            key={`${session.id}:${selected?.id ?? "none"}`}
            session={session}
            workspace={selected}
            close={closeAgent}
            onPendingChange={(value) => {
              agentPending.current = value;
            }}
          />
        </Suspense>
      )}
      {creating && (
        <CreateWorkspace
          close={() => setCreating(false)}
          created={(space) => {
            openRequest.current++;
            setCreating(false);
            setRevision((v) => v + 1);
            setSelected(space);
            dismissMobileNav();
            setMembersOpen(false);
            setChatOpen(false);
          }}
        />
      )}
    </div>
  );
}

function CreateWorkspace({
  close,
  created,
}: {
  close: () => void;
  created: (space: Workspace) => void;
}) {
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  return (
    <Modal title="新建协作空间" close={close} busy={busy}>
      <form
        onSubmit={async (e) => {
          e.preventDefault();
          if (busy) return;
          setBusy(true);
          setError("");
          try {
            const space = await api.request<Workspace>(
              "/workspaces",
              json("POST", {
                name: name.trim(),
                description: description.trim(),
              }),
            );
            created({ ...space, currentUserRole: "OWNER" });
          } catch (e) {
            setError(errorText(e));
            setBusy(false);
          }
        }}
      >
        <p className="muted">空间用来组织同一项目的文件夹和文档。</p>
        <label>
          空间名称
          <input
            autoFocus
            required
            maxLength={120}
            value={name}
            onChange={(e) => setName(e.target.value)}
            disabled={busy}
            placeholder="例如：产品研发空间"
          />
        </label>
        <label>
          空间描述 <span className="muted">（选填）</span>
          <textarea
            maxLength={1000}
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            disabled={busy}
            placeholder="这个空间将用来做什么？"
          />
        </label>
        <Alert message={error} />
        <div className="modal-actions">
          <button
            type="button"
            className="secondary"
            disabled={busy}
            onClick={close}
          >
            取消
          </button>
          <button className="primary" disabled={busy || !name.trim()}>
            {busy ? "正在创建…" : "创建空间"}
          </button>
        </div>
      </form>
    </Modal>
  );
}
