import { useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert, Modal } from "./components";
import type { Role, Workspace } from "./types";
import { usePeople, personLabel } from "./people";
import InviteMember from "./InviteMember";

export interface WorkspaceMember {
  id: number;
  workspaceId: number;
  userId: number;
  role: Role;
  status: "ACTIVE" | "SUSPENDED" | "LEFT";
  joinedAt: string;
}
const roles: Record<Role, string> = {
  OWNER: "所有者",
  ADMIN: "管理员",
  EDITOR: "编辑者",
  VIEWER: "只读成员",
};
const states = { ACTIVE: "有效", SUSPENDED: "已暂停", LEFT: "已退出" };

export default function MemberPanel({
  workspace,
  onWorkspace,
  onAccessLost,
}: {
  workspace: Workspace;
  onWorkspace: (space: Workspace) => void;
  onAccessLost: () => void;
}) {
  const [members, setMembers] = useState<WorkspaceMember[]>([]);
  const [role, setRole] = useState<Role>(workspace.currentUserRole);
  const [verified, setVerified] = useState(false);
  const [busy, setBusy] = useState(true);
  const [more, setMore] = useState(false);
  const [offset, setOffset] = useState(0);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [action, setAction] = useState<{
    member: WorkspaceMember;
    kind: "role" | "remove";
  } | null>(null);
  const [nextRole, setNextRole] = useState<Role>("EDITOR");
  const controller = useRef<AbortController | null>(null);
  const locked = useRef(false);
  const base = `/workspaces/${workspace.id}`;
  const people = usePeople(
    workspace.id,
    members.map((m) => m.userId),
  );

  async function load(append = false) {
    if (locked.current) return;
    locked.current = true;
    setBusy(true);
    setError("");
    setVerified(false);
    const signal = controller.current!.signal;
    try {
      // Refresh the actor's current permissions, not just the role captured when opening the space.
      const current = await api.request<Workspace>(base, { signal });
      const rows = await api.request<WorkspaceMember[]>(
        `${base}/members?limit=50&offset=${append ? offset : 0}`,
        { signal },
      );
      if (signal.aborted) return;
      setRole(current.currentUserRole);
      onWorkspace(current);
      setMembers((old) =>
        append
          ? [
              ...old,
              ...rows.filter((r) => !old.some((m) => m.userId === r.userId)),
            ]
          : rows,
      );
      setOffset((append ? offset : 0) + rows.length);
      setMore(rows.length === 50);
      setVerified(true);
    } catch (e) {
      if (!signal.aborted) {
        setError(errorText(e));
        if (e instanceof ApiError && e.code === "WORKSPACE_NOT_FOUND")
          onAccessLost();
      }
    } finally {
      if (!signal.aborted) {
        locked.current = false;
        setBusy(false);
      }
    }
  }
  useEffect(() => {
    controller.current = new AbortController();
    locked.current = false;
    void load();
    return () => controller.current?.abort();
  }, [workspace.id]);

  function manageable(member: WorkspaceMember) {
    return (
      verified &&
      member.status !== "LEFT" &&
      member.role !== "OWNER" &&
      (role === "OWNER" || (role === "ADMIN" && member.role !== "ADMIN"))
    );
  }
  async function submit() {
    if (!action || locked.current || !manageable(action.member)) return;
    locked.current = true;
    setBusy(true);
    setError("");
    setNotice("");
    const signal = controller.current!.signal;
    try {
      await api.request(`${base}/members/${action.member.userId}`, {
        ...(action.kind === "remove"
          ? { method: "DELETE" }
          : json("PATCH", { role: nextRole })),
        signal,
      });
      if (signal.aborted) return;
      setNotice(
        action.kind === "remove"
          ? "成员已移出空间；文档连接将失效，群聊与文件访问也会被拒绝。"
          : "角色已更新；已有文档连接会重新验证权限。",
      );
      setAction(null);
      locked.current = false;
      await load();
    } catch (e) {
      if (!signal.aborted) {
        setAction(null);
        setVerified(false);
        setError(`${errorText(e)} 请刷新成员列表确认结果后再操作。`);
      }
    } finally {
      if (!signal.aborted) {
        locked.current = false;
        setBusy(false);
      }
    }
  }
  return (
    <main className="workspace-home">
      <div className="page-heading">
        <div>
          <h1>成员与权限</h1>
          <p className="muted">
            {workspace.name} · 当前角色：{roles[role]}
          </p>
        </div>
        <div className="member-actions">
          <InviteMember workspace={{ ...workspace, currentUserRole: role }} />
          <button
            disabled={busy}
            onClick={() => {
              setNotice("");
              void load();
            }}
          >
            刷新成员
          </button>
        </div>
      </div>
      <details className="member-help">
        <summary>角色权限与邀请方式</summary>
        <p>所有者可管理其他成员，管理员可管理编辑者和只读成员。</p>
        <p>编辑者可修改文档和文件，只读成员可查看和下载。所有有效成员都可以使用空间群聊。</p>
        <p>点击“邀请成员”填写邮箱，对方会在私聊收到邀请卡片。</p>
      </details>
      <Alert message={error} />
      {notice && <p role="status">{notice}</p>}
      {busy && <p role="status">正在处理…</p>}
      {!busy && verified && !members.length && <p>暂无成员。</p>}
      <ul className="member-list" aria-label="空间成员">
        {members.map((member) => (
          <li key={member.userId}>
            <span className="avatar member-avatar" aria-hidden="true">
              {people[String(member.userId)]?.displayName?.slice(0, 1) || "·"}
            </span>
            <div className="member-identity">
              <b>
                {personLabel(people[String(member.userId)])}
                {String(member.userId) === api.currentUserId() ? " · 我" : ""}
              </b>
              <p>
                {roles[member.role]} · {states[member.status]} · 加入于{" "}
                {new Date(member.joinedAt).toLocaleString()}
              </p>
            </div>
            {manageable(member) && (
              <div className="member-actions">
                <button
                  disabled={busy}
                  aria-label={`修改用户 ${member.userId} 的角色`}
                  onClick={() => {
                    setNextRole(member.role);
                    setAction({ member, kind: "role" });
                  }}
                >
                  修改角色
                </button>
                <button
                  disabled={busy}
                  className="danger-text"
                  aria-label={`移除用户 ${member.userId}`}
                  onClick={() => setAction({ member, kind: "remove" })}
                >
                  移除
                </button>
              </div>
            )}
          </li>
        ))}
      </ul>
      {more && (
        <button disabled={busy || !verified} onClick={() => void load(true)}>
          加载更多成员
        </button>
      )}
      {action && (
        <Modal
          title={action.kind === "remove" ? "确认移除成员" : "修改成员角色"}
          busy={busy}
          close={() => setAction(null)}
        >
          <p>
            {personLabel(people[String(action.member.userId)])} · 当前角色：
            {roles[action.member.role]}
          </p>
          {action.kind === "remove" ? (
            <p>
              移出后将失去本空间的文档、文件和群聊访问权限。其账号和私人聊天不会删除；重新加入需要再次邀请。
            </p>
          ) : (
            <label>
              新角色
              <select
                value={nextRole}
                disabled={busy}
                onChange={(e) => setNextRole(e.target.value as Role)}
              >
                {(role === "OWNER"
                  ? (["ADMIN", "EDITOR", "VIEWER"] as const)
                  : (["EDITOR", "VIEWER"] as const)
                ).map((r) => (
                  <option key={r} value={r}>
                    {roles[r]}
                  </option>
                ))}
              </select>
            </label>
          )}
          <div className="member-actions">
            <button disabled={busy} onClick={() => setAction(null)}>
              取消
            </button>
            <button
              className="primary"
              disabled={
                busy ||
                (action.kind === "role" && nextRole === action.member.role)
              }
              onClick={() => void submit()}
            >
              {action.kind === "remove" ? "确认移除" : "保存角色"}
            </button>
          </div>
        </Modal>
      )}
    </main>
  );
}
