import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import type { Session, Workspace } from "./types";
import { Alert, Icon, Logo, Modal, WorkspaceArtwork } from "./components";
import FileBrowser from "./FileBrowser";
import ChatPanel from "./ChatPanel";
import MemberPanel from "./MemberPanel";
import { ChatDrafts } from "./chatDrafts";
import LocalDrafts from "./file-editing/LocalDrafts";
const AgentPanel = lazy(() => import("./agent/AgentPanel"));

const roleLabels = {
  OWNER: "所有者",
  ADMIN: "管理员",
  EDITOR: "编辑者",
  VIEWER: "只读成员",
};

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
    <WorkspaceApp key={`${session.id}:${session.sessionId ?? "legacy"}`} session={session} />
  ) : (
    <Login initialError={error} />
  );
}

function Login({ initialError }: { initialError: string }) {
  const [registering, setRegistering] = useState(false);
  const [displayName, setDisplayName] = useState("");
  const [notice, setNotice] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [error, setError] = useState(initialError);
  const [busy, setBusy] = useState(false);
  return (
    <main className="login-page">
      <section className="login-story">
        <Logo />
        <div>
          <span className="eyebrow">YOUR TEAM. ONE SHARED SPACE.</span>
          <h1>
            好想法，
            <br />
            在一起发生。
          </h1>
          <p>
            让项目、文档与团队在同一个空间相遇。
            <br />
            从整理一份文档开始，建立属于你们的工作秩序。
          </p>
          <div className="login-illustration" aria-hidden="true">
            <div className="paper paper-back" />
            <div className="paper">
              <Icon name="file" size={28} />
              <b>把想法放在一起</b>
              <i />
              <i />
              <i />
              <span className="paper-tag">Concordia workspace</span>
            </div>
            <span className="floating-folder">
              <Icon name="folder" size={34} />
            </span>
          </div>
        </div>
        <small>Concordia Cloud Cowork · 本地开发版</small>
      </section>
      <section className="login-form">
        <div className="login-form-inner">
          <span className="eyebrow">欢迎回来</span>
          <h2>{registering ? "创建账号" : "登录协作空间"}</h2>
          <p className="muted">
            {registering
              ? "注册后请使用邮箱和密码登录。"
              : "使用你的账号，继续今天的工作。"}
          </p>
          <form
            onSubmit={async (e) => {
              e.preventDefault();
              if (busy) return;
              setBusy(true);
              setError("");
              setNotice("");
              try {
                if (registering) {
                  await api.register(email, password, displayName);
                  setRegistering(false);
                  setPassword("");
                  setNotice("注册成功，请登录。邮箱已为你保留。");
                } else {
                  await api.login(email, password);
                }
              } catch (e) {
                setError(errorText(e));
              } finally {
                setBusy(false);
              }
            }}
          >
            {registering && (
              <label>
                显示名称
                <input
                  required
                  maxLength={80}
                  autoComplete="nickname"
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                  disabled={busy}
                />
              </label>
            )}
            <label>
              邮箱
              <input
                type="email"
                autoComplete="username"
                placeholder="you@team.com"
                required
                maxLength={254}
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                disabled={busy}
              />
            </label>
            <label>
              密码
              <input
                type={showPassword ? "text" : "password"}
                autoComplete={registering ? "new-password" : "current-password"}
                placeholder={
                  registering ? "设置 12–128 位密码" : "输入你的密码"
                }
                required
                minLength={registering ? 12 : undefined}
                maxLength={128}
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                disabled={busy}
              />
            </label>
            <button
              type="button"
              className="text-button password-toggle"
              aria-pressed={showPassword}
              onClick={() => setShowPassword((v) => !v)}
            >
              {showPassword ? "隐藏密码" : "显示密码"}
            </button>
            <Alert message={error} />
            {notice && <p role="status">{notice}</p>}
            <button className="primary wide" disabled={busy}>
              {busy ? "正在提交…" : registering ? "注册账号" : "登录并进入空间"}
              <Icon name="arrow" />
            </button>
          </form>
          <button
            type="button"
            disabled={busy}
            onClick={() => {
              setRegistering(!registering);
              setError("");
              setNotice("");
              setPassword("");
            }}
          >
            {registering ? "已有账号，返回登录" : "没有账号？注册"}
          </button>
          <p className="login-note">
            支持实时文本协作、聊天邀请与文件上传下载。
            <br />
            当前为开发版，请勿上传敏感或不可替代的数据。
          </p>
        </div>
      </section>
    </main>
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
    const changed = () => setRevision(value => value + 1);
    window.addEventListener("concordia:business-changed", changed);
    return () => window.removeEventListener("concordia:business-changed", changed);
  }, []);
  const [error, setError] = useState("");
  const [creating, setCreating] = useState(false);
  const [loggingOut, setLoggingOut] = useState(false);
  const openRequest = useRef(0);
  const unsaved = useRef(false);
  const agentPending = useRef(false);
  const closeAgent = () => {
    if (agentPending.current && !window.confirm("助手仍在运行或有未确认保存的草稿。关闭将停止任务并清除草稿；建议先停止并下载。仍要关闭？")) return;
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
        <span className="edition">
          工作台 <span>WORKSPACE</span>
        </span>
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
            <p className="nav-empty">创建你的第一个空间</p>
          )}
        </nav>
        <div className="sidebar-bottom">
          <div className="phase-note">
            <span className="status-dot" />
            协作工作台<small>文档 · 聊天 · 文件 · 成员</small>
          </div>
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
                ? "协作工作台"
                : "网络离线 · 请保留草稿"}
          </span>
          <button className="secondary agent-toggle" aria-expanded={agentOpen} aria-controls="agent-panel" onClick={() => agentOpen ? closeAgent() : setAgentOpen(true)}>空间助手</button>
        </header>
        <div className="global-error">
          <Alert message={error} />
          <LocalDrafts ownerId={String(session.id)} />
        </div>
        {selected && (
          <div className="workspace-view" hidden={chatOpen || membersOpen}>
            <FileBrowser
              key={selected.id}
              workspace={selected}
              visible={!chatOpen && !membersOpen}
              onDirtyChange={(value) => {
                unsaved.current = value;
              }}
            />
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
          <main className="workspace-home space-dashboard">
            <section className="dashboard-hero">
              <div className="page-heading">
                <div>
                  <span className="eyebrow">YOUR SPACE TO CREATE</span>
                  <p className="home-greeting">
                    欢迎回来，{session.displayName || "协作伙伴"}
                  </p>
                  <h1>你的协作空间</h1>
                  <p className="muted">整理文件，与团队一起把想法变成作品。</p>
                </div>
                <button className="primary" onClick={beginCreate}>
                  <Icon name="plus" />
                  新建协作空间
                </button>
              </div>
              <WorkspaceArtwork />
            </section>
            <div className="section-heading">
              <h2>
                全部空间{" "}
                <span>
                  {spaces.length}
                  {hasMore ? "+" : ""}
                </span>
              </h2>
              <button
                className="text-button"
                disabled={loading}
                onClick={() => setRevision((v) => v + 1)}
              >
                <Icon name="refresh" size={15} />
                刷新
              </button>
            </div>
            <div className="workspace-grid">
              {spaces.map((space, index) => (
                <button
                  key={space.id}
                  className="workspace-card"
                  onClick={() => void open(space)}
                >
                  <span className={`workspace-symbol tone-${index % 3}`}>
                    <Icon name="folder" size={27} />
                  </span>
                  <span className="role-badge">
                    {roleLabels[space.currentUserRole] ?? space.currentUserRole}
                  </span>
                  <h3>{space.name}</h3>
                  <p>
                    {space.description || "用文档连接团队，让想法持续生长。"}
                  </p>
                  <footer>
                    进入空间 <Icon name="arrow" size={16} />
                  </footer>
                </button>
              ))}
              {!loading && (
                <button
                  className="workspace-card new-space"
                  onClick={beginCreate}
                >
                  <span className="new-space-icon">
                    <Icon name="plus" size={26} />
                  </span>
                  <h3>开启一个新项目</h3>
                  <p>创建空间，整理你的第一份文档</p>
                </button>
              )}
            </div>
            {loading && (
              <p className="loading" role="status">
                正在加载空间…
              </p>
            )}
            {hasMore && (
              <button
                className="secondary"
                disabled={loading}
                onClick={() => void loadMore()}
              >
                加载更多空间
              </button>
            )}
            <div className="stage-banner">
              <span className="stage-number">
                <Icon name="people" size={24} />
              </span>
              <div>
                <b>给团队一个共同的起点</b>
                <p>
                  打开文档开始实时协作，邀请成员一起编辑，并在空间群聊中交流。
                </p>
              </div>
              <span className="badge">一起创造</span>
            </div>
          </main>
        )}
      </div>
      {agentOpen && <Suspense fallback={<p role="status">正在加载空间助手…</p>}>
        <AgentPanel key={`${session.id}:${selected?.id ?? "none"}`} session={session} workspace={selected} close={closeAgent} onPendingChange={value => { agentPending.current = value; }} />
      </Suspense>}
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
