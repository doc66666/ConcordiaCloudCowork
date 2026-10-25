import { useState } from "react";
import { api, errorText, json } from "./api";
import { Alert, Modal } from "./components";
import type { Workspace } from "./types";

export default function InviteMember({ workspace }: { workspace: Workspace }) {
  const [open, setOpen] = useState(false),
    [email, setEmail] = useState(""),
    [role, setRole] = useState("EDITOR");
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [sent, setSent] = useState(false);
  if (!["OWNER", "ADMIN"].includes(workspace.currentUserRole)) return null;
  return (
    <>
      <button
        className="primary invite-member-button"
        onClick={() => {
          setOpen(true);
          setError("");
          setSent(false);
        }}
      >
        邀请成员
      </button>
      {open && (
        <Modal
          title={`邀请加入「${workspace.name}」`}
          busy={busy}
          close={() => setOpen(false)}
        >
          {sent ? (
            <div className="invite-success">
              <h3>邀请已创建</h3>
              <p>
                邀请卡片正在投递到你与 {email}{" "}
                的私聊。对方登录后打开“聊天”，点击卡片的“接受邀请”，即可进入空间。
              </p>
              <button className="primary" onClick={() => setOpen(false)}>
                完成
              </button>
            </div>
          ) : (
            <form
              onSubmit={async (e) => {
                e.preventDefault();
                if (busy) return;
                setBusy(true);
                setError("");
                try {
                  await api.request(
                    `/workspaces/${workspace.id}/invitations`,
                    json("POST", {
                      email: email.trim(),
                      role,
                      expiresInHours: 24,
                    }),
                  );
                  setSent(true);
                } catch (e) {
                  setError(errorText(e));
                } finally {
                  setBusy(false);
                }
              }}
            >
              <p>
                邀请已注册的用户加入空间。对方接受后获得以下权限，邀请有效期为
                24 小时。
              </p>
              <label>
                成员邮箱
                <input
                  autoFocus
                  required
                  type="email"
                  maxLength={254}
                  value={email}
                  disabled={busy}
                  onChange={(e) => setEmail(e.target.value)}
                  placeholder="teammate@example.com"
                />
              </label>
              <label>
                加入后的角色
                <select
                  value={role}
                  disabled={busy}
                  onChange={(e) => setRole(e.target.value)}
                >
                  <option value="EDITOR">编辑者 · 可共同编辑文档</option>
                  <option value="VIEWER">只读成员 · 可查看和下载</option>
                </select>
              </label>
              <Alert message={error} />
              <div className="modal-actions">
                <button
                  type="button"
                  disabled={busy}
                  onClick={() => setOpen(false)}
                >
                  取消
                </button>
                <button className="primary" disabled={busy || !email.trim()}>
                  {busy ? "正在发送…" : "发送邀请"}
                </button>
              </div>
            </form>
          )}
        </Modal>
      )}
    </>
  );
}
