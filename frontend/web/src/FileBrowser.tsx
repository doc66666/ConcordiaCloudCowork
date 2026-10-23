import { useEffect, useState } from "react";
import { api, errorText, json } from "./api";
import type { DocumentNode, Workspace } from "./types";
import { canEdit, invalidMoveTarget } from "./types";
import { Alert, Icon, Modal } from "./components";
import RealtimeConnection from "./RealtimeConnection";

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

export default function FileBrowser({ workspace }: { workspace: Workspace }) {
  const [crumbs, setCrumbs] = useState<DocumentNode[]>([]);
  const [revision, setRevision] = useState(0);
  const [notice, setNotice] = useState("");
  const current = crumbs.at(-1) ?? null;
  return (
    <main className="files-page">
      <div className="page-heading">
        <div>
          <span className="eyebrow">SHARED WORKSPACE</span>
          <h1>{workspace.name}</h1>
          <p className="muted">
            {workspace.description || "将文件归置有序，让团队专注于创造。"}
          </p>
        </div>
        <span className="badge">
          {canEdit(workspace.currentUserRole) ? "可编辑空间" : "只读空间"}
        </span>
      </div>
      {notice && (
        <div className="notice" role="status">
          {notice}
          <button
            className="icon-button"
            aria-label="关闭提示"
            onClick={() => setNotice("")}
          >
            <Icon name="close" size={15} />
          </button>
        </div>
      )}
      <div className="file-panel">
        <nav className="breadcrumbs" aria-label="目录路径">
          <button onClick={() => setCrumbs([])}>
            <Icon name="folder" size={16} />
            空间根目录
          </button>
          {crumbs.map((node, i) => (
            <span key={node.id}>
              <Icon name="arrow" size={12} />
              <button onClick={() => setCrumbs(crumbs.slice(0, i + 1))}>
                {node.name}
              </button>
            </span>
          ))}
        </nav>
        <Directory
          key={`${workspace.id}:${current?.id ?? "root"}:${revision}`}
          workspace={workspace}
          parent={current}
          enter={(node) => setCrumbs([...crumbs, node])}
          refresh={() => setRevision((v) => v + 1)}
          completed={(message) => {
            setNotice(message);
            setRevision((v) => v + 1);
          }}
        />
      </div>
      <p className="footnote">
        路径与版本由服务端管理 · 正文支持协作同步与本地草稿保护
      </p>
    </main>
  );
}

function Directory({
  workspace,
  parent,
  enter,
  refresh,
  completed,
}: {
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
  const [selected, setSelected] = useState<DocumentNode | null>(null);
  const [action, setAction] = useState<Action | null>(null);
  const [fileBusy, setFileBusy] = useState(false);
  const [fileError, setFileError] = useState("");
  async function upload(file: File) {
    setFileError("");
    if (file.size > 10 * 1024 * 1024) { setFileError("单个文件不能超过 10 MiB。"); return; }
    setFileBusy(true);
    try {
      const form = new FormData(); form.append("file", file);
      if (parent) form.append("parentId", String(parent.id));
      await api.request<DocumentNode>(`/workspaces/${workspace.id}/files`, { method: "POST", body: form });
      completed("文件已上传。同名文件不会被覆盖。");
    } catch (e) { setFileError(errorText(e)); }
    finally { setFileBusy(false); }
  }
  async function download(node: DocumentNode) {
    if (fileBusy) return;
    setFileBusy(true); setFileError("");
    try {
      const blob = await api.download(`/workspaces/${workspace.id}/files/${node.id}/content`);
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a"); link.href = url; link.download = node.name;
      document.body.appendChild(link); link.click(); link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { setFileError(errorText(e)); }
    finally { setFileBusy(false); }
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
              placeholder="筛选已加载文件…"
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
              <label className="secondary">
                {fileBusy ? "正在传输…" : "上传文件（≤10 MiB）"}
                <input aria-label="上传文件" type="file" disabled={loading || !!error || fileBusy}
                  onChange={event => { const file = event.target.files?.[0]; event.target.value = ""; if (file) void upload(file); }} />
              </label>
              <button
                className="secondary"
                disabled={loading || !!error}
                onClick={() => setAction({ kind: "create", type: "FOLDER" })}
              >
                <Icon name="folder" />
                新建文件夹
              </button>
              <button
                className="primary"
                disabled={loading || !!error}
                onClick={() => setAction({ kind: "create", type: "DOCUMENT" })}
              >
                <Icon name="plus" />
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
              <tr key={node.id}>
                <td>
                  <button
                    className="file-name"
                    disabled={loading || (node.type === "FILE" && fileBusy)}
                    onClick={() =>
                      node.type === "FOLDER" ? enter(node) : node.type === "FILE" ? void download(node) : setSelected(node)
                    }
                  >
                    <span className={`file-symbol ${node.type.toLowerCase()}`}>
                      <Icon
                        name={node.type === "FOLDER" ? "folder" : "file"}
                        size={21}
                      />
                    </span>
                    <span>{node.name}</span>
                    {node.type === "FOLDER" && <Icon name="arrow" size={13} />}
                  </button>
                </td>
                <td className="muted">
                  {node.type === "FOLDER" ? "文件夹" : node.type === "FILE" ? "普通文件" : "协作文档"}
                </td>
                <td className="muted">{time(node.updatedAt)}</td>
                <td>
                  <div className="row-actions">
                    {node.type === "FILE" && <button disabled={fileBusy} onClick={() => void download(node)} aria-label={`下载 ${node.name}`}>下载</button>}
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
          <h3>{filter ? "没有匹配的已加载文件" : "这里还是一张白纸"}</h3>
          <p>
            {filter
              ? "尝试其他名称，或加载更多文件。"
              : "创建一个文件夹，或从第一份文档开始。"}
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
      {selected && (
        <Modal title={selected.name} close={() => setSelected(null)}>
          <div className="document-placeholder">
            <Icon name="file" size={38} />
            <h3>协作正文</h3>
            <p>
              连接后开始编辑。同步暂时中断时，可继续编写本地草稿；请留意云端保存状态。
            </p>
          </div>
          <dl className="metadata">
            <dt>节点 ID</dt>
            <dd>{selected.id}</dd>
            <dt>逻辑路径</dt>
            <dd>{selected.path}</dd>
            <dt>当前版本</dt>
            <dd>{selected.rowVersion}</dd>
          </dl>
          <RealtimeConnection key={selected.id} documentId={selected.id} />
          <div className="modal-actions">
            <button className="primary" onClick={() => setSelected(null)}>
              知道了
            </button>
          </div>
        </Modal>
      )}
      {action && (
        <NodeAction
          action={action}
          workspaceId={workspace.id}
          parentId={parent?.id ?? null}
          close={() => setAction(null)}
          completed={completed}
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
}: {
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
      if (action.kind === "create")
        await api.request(
          path,
          json("POST", { name: name.trim(), parentId, type: action.type }),
        );
      else if (action.kind === "rename")
        await api.request(
          `${path}/${action.node.id}/name`,
          json("PATCH", {
            name: name.trim(),
            rowVersion: action.node.rowVersion,
          }),
        );
      else if (action.kind === "move")
        await api.request(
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
