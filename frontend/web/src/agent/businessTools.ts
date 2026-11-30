import { tool } from "@langchain/core/tools";
import { z } from "zod";
import { ApiError } from "../api";
import type { DocumentNode, Workspace } from "../types";
import type { AgentContext, AgentEvent, BusinessClient } from "./runtime";
import type { FileToolExecutor } from "./fileTools";

// All writes reuse the logged-in API client. No arbitrary URL, identity, or cross-space tool.
export function businessTools(context: AgentContext, signal: AbortSignal, emit: (event: AgentEvent) => void,
  client: BusinessClient, execute: FileToolExecutor, canCreateWorkspace = () => true, onUncertain = () => {}) {
  const receipts = new Map<string, unknown>();
  let uncertain = false, busy = false, createdWorkspace = false, requestSent = false;
  const id = z.number().int().positive().safe();
  const name = z.string().trim().min(1).max(255).refine(v => !/[\/\\\u0000-\u001f\u007f]/.test(v) && ![".", ".."].includes(v));
  const version = z.number().int().nonnegative().safe();
  const guard = () => { signal.throwIfAborted(); if (client.currentUserId() !== String(context.user.id)) throw new Error("SESSION_CHANGED"); };
  const space = () => { if (!context.workspace) throw new Error("请先选择空间"); return context.workspace.id; };
  const nodeResult = (n: DocumentNode) => ({ id: n.id, workspaceId: n.workspaceId, name: n.name, type: n.type, parentId: n.parentId, rowVersion: n.rowVersion });
  async function write(name: string, args: unknown, action: () => Promise<unknown>) {
    return execute(name, async () => {
      guard();
      if (uncertain) return { error: "WRITE_UNCERTAIN", message: "本轮有写入结果不确定，请用户刷新核对后再开始新任务；不能继续写入。" };
      if (busy) return { error: "TOOL_BUSY", message: "业务操作必须按顺序执行，请等待前一个工具返回。" };
      const key = JSON.stringify([name, context.workspace?.id, args]);
      if (receipts.has(key)) return receipts.get(key);
      busy = true;
      requestSent = false;
      try {
        const result = await action();
        receipts.set(key, result);
        return result;
      } catch (error) {
        if (requestSent && !(error instanceof ApiError && error.status >= 400 && error.status < 500 && error.status !== 408)) {
          uncertain = true;
          emit({ type: "notice", message: "业务请求未确认完成，可能已在服务器生效。本轮已停止业务写入；请刷新目录/空间/邀请记录核对，不要直接重复执行。" });
          onUncertain();
        }
        throw error;
      } finally { busy = false; }
    });
  }
  async function request<T>(path: string, method: string, body: unknown): Promise<T> {
    guard();
    requestSent = true;
    return client.request<T>(path, { method, body: body instanceof FormData ? body : JSON.stringify(body), signal });
  }
  function changed(workspaceId: number, node?: DocumentNode) {
    if (client.currentUserId() === String(context.user.id)) emit({ type: "business-changed", workspaceId, node });
  }
  return [
    tool(({ name, description }) => write("create_workspace", { name, description }, async () => {
      if (createdWorkspace) return { error: "WORKSPACE_ALREADY_CREATED", message: "每次任务只创建一个空间；本轮后续操作已指向该新空间。" };
      if (!canCreateWorkspace()) return { error: "FILE_TASK_ACTIVE", message: "本轮已打开编辑文件，不能再切换空间；请另起任务创建空间。" };
      const w = await request<Workspace>("/workspaces", "POST", { name, description });
      createdWorkspace = true;
      context.workspace = { id: w.id, name: w.name };
      changed(w.id);
      emit({ type: "notice", message: `已创建空间「${w.name}」。本轮后续工具将在这个新空间操作；结束后可从侧栏打开。` });
      return { created: true, id: w.id, name: w.name, message: "本轮当前空间已切到新空间。" };
    }), { name: "create_workspace", description: "按用户要求创建空间，当前登录者为所有者。本轮后续所有工具切到这个新空间；不改变页面选中空间。每任务最多一个。",
      schema: z.object({ name: z.string().trim().min(1).max(100), description: z.string().max(500).nullable() }).strict() }),
    tool(({ name, parentId }) => write("create_folder", { name, parentId }, async () => {
      const w = space(), n = await request<DocumentNode>(`/workspaces/${w}/nodes`, "POST", { name, parentId, type: "FOLDER" });
      changed(w, n); return { created: true, ...nodeResult(n) };
    }), { name: "create_folder", description: "在本轮当前空间创建文件夹；parentId=null为根目录。只在用户要求时创建，不猜测父目录ID。",
      schema: z.object({ name, parentId: id.nullable() }).strict() }),
    tool(({ name, parentId, content }) => write("create_document", { name, parentId, content }, async () => {
      const w = space(), blob = new Blob([content], { type: "text/plain;charset=utf-8" });
      if (blob.size > 64 * 1024) return { error: "FILE_TOO_LARGE", message: "创建文本限64KiB，不截断保存。" };
      const form = new FormData(); form.append("file", blob, name);
      if (parentId !== null) form.append("parentId", String(parentId));
      const n = await request<DocumentNode>(`/workspaces/${w}/files`, "POST", form);
      changed(w, n); return { created: true, saved: true, ...nodeResult(n) };
    }), { name: "create_document", description: "将撰写的完整正文作为普通UTF-8 .md/.txt/.csv文件上传创建，非Yjs实时文档。同名会报错，不覆盖原文件；已有文件改写需用编辑锁工具。",
      schema: z.object({ name: name.refine(v => /\.(md|markdown|txt|csv)$/i.test(v)), parentId: id.nullable(), content: z.string().max(32000) }).strict() }),
    tool(({ email, role }) => write("invite_member", { email, role }, async () => {
      const w = space();
      const result = await request<{ id: number; status: string }>(`/workspaces/${w}/invitations`, "POST", { email, role, expiresInHours: 24 });
      changed(w);
      return { created: true, invitationId: result.id, status: result.status, message: "邀请已创建，24小时有效。成员须自行接受；聊天卡片由已有投递链路异步处理，不代表已经入群或已送达。" };
    }), { name: "invite_member", description: "邀请用户明确指定邮箱的已注册成员加入本轮当前空间；角色必须由用户指定，未指定先询问。需所有者/管理员权限，只支持EDITOR或VIEWER，24小时有效。",
      schema: z.object({ email: z.string().trim().email().max(254), role: z.enum(["EDITOR", "VIEWER"]) }).strict() }),
    tool(({ nodeId, rowVersion, name }) => write("rename_node", { nodeId, rowVersion, name }, async () => {
      const w = space(), n = await request<DocumentNode>(`/workspaces/${w}/nodes/${nodeId}/name`, "PATCH", { name, rowVersion });
      changed(w, n); return { renamed: true, ...nodeResult(n) };
    }), { name: "rename_node", description: "重命名本轮当前空间的文件或文件夹。ID及rowVersion从目录工具结果获取，冲突须重新读取。不能绕过Agent文件锁。",
      schema: z.object({ nodeId: id, rowVersion: version, name }).strict() }),
    tool(({ nodeId, rowVersion, targetParentId }) => write("move_node", { nodeId, rowVersion, targetParentId }, async () => {
      const w = space(), n = await request<DocumentNode>(`/workspaces/${w}/nodes/${nodeId}/parent`, "PATCH", { targetParentId, rowVersion });
      changed(w, n); return { moved: true, ...nodeResult(n) };
    }), { name: "move_node", description: "同空间移动文件或文件夹；targetParentId=null为根目录。ID及rowVersion从工具结果获取，不跨空间移动，不绕过文件锁。",
      schema: z.object({ nodeId: id, rowVersion: version, targetParentId: id.nullable() }).strict() }),
  ];
}
