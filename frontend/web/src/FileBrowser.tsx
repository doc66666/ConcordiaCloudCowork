import { SpaceMark } from "./SpaceMark";
import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { api, errorText, json } from "./api";
import type { DocumentNode, Workspace } from "./types";
import { canEdit, invalidMoveTarget } from "./types";
import { Alert, Icon, Modal, FileGlyph } from "./components";
import RealtimeConnection from "./RealtimeConnection";
import FilePreview from "./FilePreview";
import InviteMember from "./InviteMember";
const FileEditor = lazy(() => import("./file-editing/FileEditor"));
const isEditableFile = (name: string) => /\.(txt|md|markdown|csv|xlsx|docx|cpp|c|h|hpp|cc|java|py|rs|js|jsx|ts|tsx|json|yaml|yml|xml|html|css|scss|sql|sh|toml|ini|log)$/i.test(name);

type Action =
  | { kind: "create"; type: "FOLDER" | "DOCUMENT" }
  | { kind: "rename" | "move" | "delete"; node: DocumentNode };
const nodesPath = (workspaceId: number) => `/workspaces/${workspaceId}/nodes`;

function useDirectory(workspaceId: number, parentId: number | null) {
  const [nodes, setNodes] = useState<DocumentNode[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [more, setMore] = useState(false);
  const query = (afterId: number) =>
    `${nodesPath(workspaceId)}?limit=100&afterId=${afterId}${parentId === null ? "" : "&parentId=" + parentId}`;
  useEffect(() => {
    const controller = new AbortController();
    api
      .request<DocumentNode[]>(query(0), { signal: controller.signal })
      .then((items) => {
        setNodes(items);
        setMore(items.length === 100);
      })
      .catch((e) => {
        if (!controller.signal.aborted) setError(errorText(e));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
    // The owner mounts this hook's component with a workspace/parent/revision key.
  }, []);
  async function loadMore() {
    setLoading(true);
    setError("");
    try {
      const items = await api.request<DocumentNode[]>(
        query(nodes.at(-1)?.id ?? 0),
      );
      setNodes((old) => [
        ...old,
        ...items.filter((item) => !old.some((node) => node.id === item.id)),
      ]);
      setMore(items.length === 100);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setLoading(false);
    }
  }
  return { nodes, loading, error, more, loadMore };
}

export default function FileBrowser({
  workspace,
  visible = true,
  onDirtyChange,
}: {
  onDirtyChange?: (dirty: boolean) => void;
  workspace: Workspace;
  visible?: boolean;
}) {
  const [crumbs, setCrumbs] = useState<DocumentNode[]>([]),
    [revision, setRevision] = useState(0),
    [notice, setNotice] = useState("");
  const [tabs, setTabs] = useState<DocumentNode[]>([]),
    [active, setActive] = useState<number | null>(null);
  const dirty = useRef(new Set<number>());
  const editedCopies = useRef(new Set<number>());
  useEffect(() => {
    const saved = (event: Event) => {
      const node = (event as CustomEvent<DocumentNode>).detail;
      if (node.workspaceId !== workspace.id) return;
      setTabs(old => old.map(tab => tab.id === node.id ? node : tab));
      setRevision(value => value + 1);
      setNotice(`助手已保存 ${node.name}；未保存的人工草稿会保留。`);
    };
    window.addEventListener("concordia:file-saved", saved);
    const changed = (event: Event) => {
      const { workspaceId, node } = (event as CustomEvent<{ workspaceId: number; node?: DocumentNode }>).detail;
      if (workspaceId !== workspace.id) return;
      if (node) {
        setTabs(old => old.map(tab => tab.id === node.id ? node : tab));
        // An ancestor may have moved; reset navigation rather than keep stale breadcrumbs.
        if (node.type === "FOLDER") setCrumbs([]);
      }
      setRevision(value => value + 1);
      setNotice("助手已更新空间内容；未保存的人工草稿会保留。");
    };
    window.addEventListener("concordia:business-changed", changed);
    return () => {
      window.removeEventListener("concordia:file-saved", saved);
      window.removeEventListener("concordia:business-changed", changed);
    };
  }, [workspace.id]);
  const [dirtyVersion, setDirtyVersion] = useState(0);
  const dirtyCallback = useRef(onDirtyChange);
  dirtyCallback.current = onDirtyChange;
  const [explorerOpen, setExplorerOpen] = useState(true);
  useEffect(() => {
    dirtyCallback.current?.(dirty.current.size > 0);
  }, [dirtyVersion]);
  useEffect(() => () => dirtyCallback.current?.(false), []);
  function markDirty(id: number, value: boolean) {
    if (dirty.current.has(id) === value) return;
    if (value) dirty.current.add(id);
    else dirty.current.delete(id);
    setDirtyVersion((v) => v + 1);
  }
  const tabBar = useRef<HTMLDivElement>(null);
  useEffect(() => {
    tabBar.current
      ?.querySelector<HTMLElement>('[aria-selected="true"]')
      ?.scrollIntoView?.({ block: "nearest", inline: "nearest" });
  }, [active]);
  const current = crumbs.at(-1) ?? null;
  function openFile(node: DocumentNode) {
    if (!tabs.some((t) => t.id === node.id) && tabs.length >= 8) {
      setNotice("最多同时打开 8 个文件，请先关闭一个标签。");
      return;
    }
    setTabs((old) =>
      old.some((t) => t.id === node.id)
        ? old.map((t) => (t.id === node.id ? node : t))
        : [...old, node],
    );
    setActive(node.id);
    if (window.innerWidth <= 760) setExplorerOpen(false);
  }
  function closeFile(id: number) {
    if (
      dirty.current.has(id) &&
      !window.confirm(
        "此文件还有未保存的修改。请先保存或下载当前内容，否则可能丢失。仍要关闭？",
      )
    )
      return;
    setTabs((old) => old.filter((t) => t.id !== id));
    markDirty(id, false);
    if (active === id) {
      const index = tabs.findIndex((t) => t.id === id);
      setActive((tabs[index + 1] ?? tabs[index - 1])?.id ?? null);
    }
  }
  return (
    <main className="files-page workbench">
      <header className="workbench-heading">
        <button
          className="icon-button explorer-toggle"
          aria-label={explorerOpen ? "收起文件目录" : "展开文件目录"}
          aria-expanded={explorerOpen}
          aria-controls="file-explorer"
          onClick={() => setExplorerOpen((v) => !v)}
        >
          <Icon name="folder" />
        </button>
        <h1>{workspace.name}</h1>
        <span className="badge">
          {canEdit(workspace.currentUserRole) ? "可编辑空间" : "只读空间"}
        </span>
        <InviteMember workspace={workspace} />
      </header>
      {notice && (
        <div className="notice" role="status">
          {notice}
          <button aria-label="关闭提示" onClick={() => setNotice("")}>
            ×
          </button>
        </div>
      )}
      <div
        className={`workbench-body ${explorerOpen ? "explorer-open" : "explorer-closed"}`}
      >
        <aside
          id="file-explorer"
          className="file-panel explorer"
          hidden={!explorerOpen}
        >
          <nav className="breadcrumbs" aria-label="目录路径">
            <button onClick={() => setCrumbs([])}>空间根目录</button>
            {crumbs.map((node, i) => (
              <span key={node.id}>
                {" "}
                /{" "}
                <button onClick={() => setCrumbs(crumbs.slice(0, i + 1))}>
                  {node.name}
                  {dirty.current.has(node.id) && (
                    <span className="unsaved-dot" aria-label="有未同步修改">
                      ●
                    </span>
                  )}
                </button>
              </span>
            ))}
          </nav>
          <Directory
            key={`${workspace.id}:${current?.id ?? "root"}:${revision}`}
            workspace={workspace}
            parent={current}
            activeId={active}
            enter={(node) => setCrumbs([...crumbs, node])}
            openFile={openFile}
            refresh={() => setRevision((v) => v + 1)}
            onChanged={(action, updated) => {
              if (action.kind === "create") return;
              if (action.kind === "delete") {
                const removed = tabs.filter(
                  (t) =>
                    t.id === action.node.id ||
                    t.path.startsWith(action.node.path + "."),
                );
                setTabs((old) =>
                  old.filter((t) => !removed.some((r) => r.id === t.id)),
                );
                removed.forEach((t) => markDirty(t.id, false));
                if (removed.some((t) => t.id === active)) setActive(null);
              } else if (updated)
                setTabs((old) =>
                  old.map((t) =>
                    t.id === updated.id
                      ? updated
                      : t.path.startsWith(action.node.path + ".")
                        ? {
                            ...t,
                            path:
                              updated.path +
                              t.path.slice(action.node.path.length),
                          }
                        : t,
                  ),
                );
            }}
            completed={(message) => {
              setNotice(message);
              setRevision((v) => v + 1);
            }}
          />
        </aside>
        <section className="editor-stage">
          <div
            className="editor-tabs"
            ref={tabBar}
            role="tablist"
            aria-label="打开的文件"
          >
            {tabs.map((node) => (
              <div
                className={`editor-tab ${active === node.id ? "active" : ""}`}
                key={node.id}
              >
                <button
                  role="tab"
                  aria-selected={active === node.id}
                  aria-controls={`panel-${node.id}`}
                  id={`tab-${node.id}`}
                  onClick={() => setActive(node.id)}
                  title={node.name}
                  tabIndex={active === node.id ? 0 : -1}
                  onKeyDown={(event) => {
                    const index = tabs.findIndex((t) => t.id === node.id);
                    const next =
                      event.key === "ArrowRight"
                        ? (index + 1) % tabs.length
                        : event.key === "ArrowLeft"
                          ? (index + tabs.length - 1) % tabs.length
                          : event.key === "Home"
                            ? 0
                            : event.key === "End"
                              ? tabs.length - 1
                              : -1;
                    if (next >= 0) {
                      event.preventDefault();
                      setActive(tabs[next].id);
                      document.getElementById(`tab-${tabs[next].id}`)?.focus();
                    }
                  }}
                >
                  <FileGlyph name={node.name} />
                  {node.name}
                  {dirty.current.has(node.id) && (
                    <span className="unsaved-dot" aria-label="有未同步修改">
                      ●
                    </span>
                  )}
                </button>
                <button
                  className="tab-close"
                  aria-label={`关闭 ${node.name}`}
                  onClick={() => closeFile(node.id)}
                >
                  ×
                </button>
              </div>
            ))}
          </div>
          {!active && (
            <div className="editor-welcome">
              <SpaceMark seed={0} />
              <h2>打开文件，开始协作</h2>
              {explorerOpen ? (
                <p>从目录中选择文件，可同时打开多个标签页。</p>
              ) : (
                <button className="secondary" onClick={() => setExplorerOpen(true)}>打开文件目录</button>
              )}
            </div>
          )}
          {tabs.map((node) => (
            <div
              className="editor-panel"
              role="tabpanel"
              id={`panel-${node.id}`}
              aria-labelledby={`tab-${node.id}`}
              hidden={active !== node.id}
              key={node.id}
            >
              {node.type === "DOCUMENT" ? (
                <RealtimeConnection
                  documentId={node.id}
                  workspaceId={workspace.id}
                  name={node.name}
                  autoConnect
                  active={active === node.id && visible}
                  onDirty={(value) => {
                    markDirty(node.id, value);
                  }}
                />
              ) : isEditableFile(node.name) ? (
                <Suspense fallback={<p role="status">正在加载编辑器…</p>}>
                  <FileEditor workspaceId={workspace.id} node={node} active={active === node.id && visible} canEdit={canEdit(workspace.currentUserRole)} preserveOriginal={!editedCopies.current.has(node.id)}
                    onDirty={value => markDirty(node.id, value)}
                    onSaved={saved => {
                      if (saved.id !== node.id) editedCopies.current.add(saved.id);
                      setRevision(v => v + 1);
                      setTabs(old => old.map(t => t.id === node.id ? saved : t));
                      if (active === node.id) setActive(saved.id);
                    }} />
                </Suspense>
              ) : (
                <FilePreview workspaceId={workspace.id} node={node} />
              )}
            </div>
          ))}
        </section>
      </div>
    </main>
  );
}

function Directory({
  workspace,
  parent,
  enter,
  refresh,
  completed,
  openFile,
  onChanged,
  activeId,
}: {
  activeId: number | null;
  openFile: (node: DocumentNode) => void;
  onChanged: (action: Action, updated?: DocumentNode) => void;
  workspace: Workspace;
  parent: DocumentNode | null;
  enter: (node: DocumentNode) => void;
  refresh: () => void;
  completed: (message: string) => void;
}) {
  const { nodes, loading, error, more, loadMore } = useDirectory(
    workspace.id,
    parent?.id ?? null,
  );
  const [filter, setFilter] = useState("");
  const [action, setAction] = useState<Action | null>(null);
  const [fileBusy, setFileBusy] = useState(false);
  const [fileError, setFileError] = useState("");
  async function upload(file: File) {
    setFileError("");
    if (file.size > 10 * 1024 * 1024) {
      setFileError("单个文件不能超过 10 MiB。");
      return;
    }
    setFileBusy(true);
    try {
      const form = new FormData();
      form.append("file", file);
      if (parent) form.append("parentId", String(parent.id));
      await api.request<DocumentNode>(`/workspaces/${workspace.id}/files`, {
        method: "POST",
        body: form,
      });
      completed("文件已上传。同名文件不会被覆盖。");
    } catch (e) {
      setFileError(errorText(e));
    } finally {
      setFileBusy(false);
    }
  }
  async function download(node: DocumentNode) {
    if (fileBusy) return;
    setFileBusy(true);
    setFileError("");
    try {
      const blob = await api.download(
        `/workspaces/${workspace.id}/files/${node.id}/content`,
      );
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = node.name;
      document.body.appendChild(link);
      link.click();
      link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) {
      setFileError(errorText(e));
    } finally {
      setFileBusy(false);
    }
  }
  const editable = canEdit(workspace.currentUserRole);
  const filtered = nodes.filter((node) =>
    node.name.toLocaleLowerCase().includes(filter.toLocaleLowerCase()),
  );
  const time = (value: string) =>
    new Date(value).toLocaleString("zh-CN", {
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
    });
  return (
    <>
      <div className="file-toolbar">
        <div className="toolbar-title">
          <h2>{parent?.name ?? "全部文件"}</h2>
          <span>
            {nodes.length}
            {more ? "+" : ""} 项
          </span>
        </div>
        <div className="toolbar-buttons">
          <div className="search-input">
            <Icon name="search" size={16} />
            <input
              aria-label="筛选已加载文件"
              placeholder="筛选已加载文件"
              value={filter}
              onChange={(e) => setFilter(e.target.value)}
            />
          </div>
          <button
            className="icon-button"
            aria-label="刷新目录"
            disabled={loading}
            onClick={refresh}
          >
            <Icon name="refresh" />
          </button>
          {editable && (
            <>
              <label className="secondary" title="上传文件（≤10 MiB）">
                <Icon name="upload" size={15} />
                {fileBusy ? "上传中" : "上传"}
                <input
                  aria-label="上传文件"
                  type="file"
                  disabled={loading || !!error || fileBusy}
                  onChange={(event) => {
                    const file = event.target.files?.[0];
                    event.target.value = "";
                    if (file) void upload(file);
                  }}
                />
              </label>
              <button
                className="secondary"
                aria-label="新建文件夹"
                disabled={loading || !!error}
                onClick={() => setAction({ kind: "create", type: "FOLDER" })}
              >
                <Icon name="folder" size={15} />
                文件夹
              </button>
              <button
                className="primary"
                disabled={loading || !!error}
                onClick={() => setAction({ kind: "create", type: "DOCUMENT" })}
              >
                <Icon name="plus" size={15} />
                新建文档
              </button>
            </>
          )}
        </div>
      </div>
      <Alert message={error} />
      <Alert message={fileError} />
      <div className="table-scroll">
        <table className="file-table">
          <thead>
            <tr>
              <th>名称</th>
              <th>类型</th>
              <th>最近修改</th>
              <th>
                <span className="sr-only">操作</span>
              </th>
            </tr>
          </thead>
          <tbody>
            {filtered.map((node) => (
              <tr
                key={node.id}
                className={activeId === node.id ? "selected-file" : undefined}
              >
                <td>
                  <button
                    className="file-name"
                    title={node.name}
                    disabled={loading || (node.type === "FILE" && fileBusy)}
                    onClick={() =>
                      node.type === "FOLDER" ? enter(node) : openFile(node)
                    }
                  >
                    <FileGlyph
                      name={node.name}
                      folder={node.type === "FOLDER"}
                    />
                    <span>{node.name}</span>
                    {node.type === "FOLDER" && <Icon name="arrow" size={13} />}
                  </button>
                </td>
                <td className="muted">
                  {node.type === "FOLDER"
                    ? "文件夹"
                    : node.type === "FILE"
                      ? "普通文件"
                      : "协作文档"}
                </td>
                <td className="muted">{time(node.updatedAt)}</td>
                <td>
                  <div className="row-actions">
                    {node.type === "FILE" && (
                      <button
                        className="icon-button"
                        title="下载原文件"
                        disabled={fileBusy}
                        onClick={() => void download(node)}
                        aria-label={`下载 ${node.name}`}
                      >
                        <Icon name="download" size={16} />
                      </button>
                    )}
                    {editable && (
                      <>
                        <button
                          className="icon-button"
                          aria-label={`重命名 ${node.name}`}
                          title="重命名"
                          disabled={loading}
                          onClick={() => setAction({ kind: "rename", node })}
                        >
                          <Icon name="edit" size={16} />
                        </button>
                        <button
                          className="icon-button"
                          aria-label={`移动 ${node.name}`}
                          title="移动"
                          disabled={loading}
                          onClick={() => setAction({ kind: "move", node })}
                        >
                          <Icon name="move" size={17} />
                        </button>
                        <button
                          className="icon-button danger-text"
                          aria-label={`删除 ${node.name}`}
                          title="删除"
                          disabled={loading}
                          onClick={() => setAction({ kind: "delete", node })}
                        >
                          <Icon name="trash" size={16} />
                        </button>
                      </>
                    )}
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {!loading && !error && !filtered.length && (
        <div className="empty-state">
          <span className="empty-icon">
            <Icon name="folder" size={33} />
          </span>
          <h3>{filter ? "没有匹配的已加载文件" : "目录为空"}</h3>
          <p>
            {filter
              ? "尝试其他名称，或加载更多文件。"
              : editable ? "可新建文档或上传文件，单个文件最大 10 MiB。" : "此目录下暂无文件。"}
          </p>
        </div>
      )}
      {loading && (
        <p className="loading" role="status">
          正在加载目录…
        </p>
      )}
      {more && (
        <div className="load-more">
          <button
            className="secondary"
            disabled={loading}
            onClick={() => void loadMore()}
          >
            加载更多文件
          </button>
        </div>
      )}
      {action && (
        <NodeAction
          action={action}
          workspaceId={workspace.id}
          parentId={parent?.id ?? null}
          close={() => setAction(null)}
          completed={completed}
          changed={(updated) => onChanged(action, updated)}
        />
      )}
    </>
  );
}

function NodeAction({
  action,
  workspaceId,
  parentId,
  close,
  completed,
  changed,
}: {
  changed: (updated?: DocumentNode) => void;
  action: Action;
  workspaceId: number;
  parentId: number | null;
  close: () => void;
  completed: (message: string) => void;
}) {
  const [name, setName] = useState(
    action.kind === "rename" ? action.node.name : "",
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [targetCrumbs, setTargetCrumbs] = useState<DocumentNode[]>([]);
  const [targetReady, setTargetReady] = useState(false);
  const title =
    action.kind === "create"
      ? `新建${action.type === "FOLDER" ? "文件夹" : "文档"}`
      : { rename: "重命名", move: "移动到", delete: "永久删除" }[action.kind];
  const target = targetCrumbs.at(-1) ?? null;
  const navigateTarget = (next: DocumentNode[]) => {
    if ((next.at(-1)?.id ?? null) !== (target?.id ?? null))
      setTargetReady(false);
    setTargetCrumbs(next);
  };
  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const path = nodesPath(workspaceId);
      let updated: DocumentNode | undefined;
      if (action.kind === "create")
        await api.request(
          path,
          json("POST", { name: name.trim(), parentId, type: action.type }),
        );
      else if (action.kind === "rename")
        updated = await api.request<DocumentNode>(
          `${path}/${action.node.id}/name`,
          json("PATCH", {
            name: name.trim(),
            rowVersion: action.node.rowVersion,
          }),
        );
      else if (action.kind === "move")
        updated = await api.request<DocumentNode>(
          `${path}/${action.node.id}/parent`,
          json("PATCH", {
            targetParentId: target?.id ?? null,
            rowVersion: action.node.rowVersion,
          }),
        );
      else
        await api.request(
          `${path}/${action.node.id}?rowVersion=${action.node.rowVersion}`,
          { method: "DELETE" },
        );
      changed(updated);
      completed(
        action.kind === "delete"
          ? "节点及其后代已永久删除。"
          : action.kind === "move"
            ? "移动完成，目录已更新。"
            : action.kind === "rename"
              ? "名称已更新。"
              : "创建成功。",
      );
    } catch (e) {
      setError(errorText(e));
      setBusy(false);
    }
  };
  return (
    <Modal title={title} close={close} busy={busy}>
      <form
        onSubmit={(e) => {
          e.preventDefault();
          void submit();
        }}
      >
        {action.kind === "move" ? (
          <>
            <p className="muted">
              将 <b>{action.node.name}</b> 移动至以下目录。
            </p>
            <nav
              className="breadcrumbs picker-crumbs"
              aria-label="目标目录路径"
            >
              <button
                type="button"
                disabled={busy}
                onClick={() => navigateTarget([])}
              >
                空间根目录
              </button>
              {targetCrumbs.map((node, i) => (
                <span key={node.id}>
                  <Icon name="arrow" size={12} />
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => navigateTarget(targetCrumbs.slice(0, i + 1))}
                  >
                    {node.name}
                  </button>
                </span>
              ))}
            </nav>
            <FolderPicker
              key={target?.id ?? "root"}
              workspaceId={workspaceId}
              parentId={target?.id ?? null}
              source={action.node}
              busy={busy}
              ready={setTargetReady}
              enter={(node) => navigateTarget([...targetCrumbs, node])}
            />
            <p className="muted small">
              保留原名。同名冲突将被拒绝，不覆盖已有文件。
            </p>
          </>
        ) : action.kind === "delete" ? (
          <>
            <div className="delete-warning">
              <Icon name="trash" size={24} />
              <p>
                将永久删除 <b>{action.node.name}</b>
                {action.node.type === "FOLDER" ? " 及其全部当前后代" : ""}
                。没有回收站，此操作不可撤销。
              </p>
            </div>
            <label>
              输入完整名称以确认
              <input
                autoFocus
                value={name}
                onChange={(e) => setName(e.target.value)}
                disabled={busy}
                placeholder={action.node.name}
                required
              />
            </label>
            <p className="muted small">
              默认最多删除 1000
              个节点，超限整次拒绝。删除范围以服务端执行时为准。
            </p>
          </>
        ) : (
          <label>
            名称
            <input
              autoFocus
              value={name}
              onChange={(e) => setName(e.target.value)}
              disabled={busy}
              required
              maxLength={255}
              placeholder={
                action.kind === "create" && action.type === "FOLDER"
                  ? "例如：设计资料"
                  : "例如：项目说明"
              }
            />
          </label>
        )}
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
          <button
            className={action.kind === "delete" ? "danger" : "primary"}
            disabled={
              busy ||
              (action.kind === "move"
                ? !targetReady
                : action.kind === "delete"
                  ? name !== action.node.name
                  : !name.trim())
            }
          >
            {busy
              ? "正在处理…"
              : action.kind === "delete"
                ? "确认永久删除"
                : action.kind === "move"
                  ? "移动到此目录"
                  : "保存"}
          </button>
        </div>
      </form>
    </Modal>
  );
}

function FolderPicker({
  workspaceId,
  parentId,
  source,
  busy,
  ready,
  enter,
}: {
  workspaceId: number;
  parentId: number | null;
  source: DocumentNode;
  busy: boolean;
  ready: (value: boolean) => void;
  enter: (node: DocumentNode) => void;
}) {
  const { nodes, loading, error, more, loadMore } = useDirectory(
    workspaceId,
    parentId,
  );
  useEffect(() => {
    ready(!loading && !error);
  }, [loading, error, ready]);
  const folders = nodes.filter((node) => node.type === "FOLDER");
  return (
    <div className="folder-picker">
      <Alert message={error} />
      {folders.map((node) => (
        <button
          type="button"
          key={node.id}
          className="picker-folder"
          disabled={busy || loading || invalidMoveTarget(source, node)}
          onClick={() => enter(node)}
        >
          <Icon name="folder" />
          <span>{node.name}</span>
          <Icon name="arrow" size={14} />
        </button>
      ))}
      {!loading && !error && !folders.length && (
        <p className="muted">此页没有子文件夹，可以选择当前目录。</p>
      )}
      {loading && <p role="status">正在加载…</p>}
      {more && (
        <button
          type="button"
          className="text-button"
          disabled={busy || loading}
          onClick={() => void loadMore()}
        >
          加载更多目标
        </button>
      )}
    </div>
  );
}
