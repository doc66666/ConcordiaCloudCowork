import { expect, it, vi } from "vitest";
import { ApiError } from "../api";
import { businessTools } from "./businessTools";
import type { AgentContext, AgentEvent, BusinessClient } from "./runtime";

function setup(canCreate = () => true) {
  const context: AgentContext = { user: { id: 17, email: "alice@example.test", displayName: "Alice" }, workspace: { id: 23, name: "Project" } };
  const controller = new AbortController(), emit = vi.fn<(e: AgentEvent) => void>(), uncertain = vi.fn();
  const request = vi.fn<BusinessClient["request"]>().mockResolvedValue({ id: 45, workspaceId: 23, name: "notes.md", type: "FILE", parentId: null, rowVersion: 2 });
  const currentUserId = vi.fn().mockReturnValue("17");
  const client: BusinessClient = { request: <T>(...args: Parameters<BusinessClient["request"]>) => request(...args) as Promise<T>, currentUserId };
  const tools = businessTools(context, controller.signal, emit, client, async (_name, action) => JSON.stringify(await action()), canCreate, uncertain);
  const call = async (name: string, args: object) => {
    const selected = tools.find(t => t.name === name)! as unknown as { invoke(args: object): Promise<string> };
    return JSON.parse(await selected.invoke(args));
  };
  return { context, controller, emit, uncertain, request, currentUserId, tools, call };
}

it("creates a workspace without changing the user-selected scope and never creates a second space", async () => {
  const s = setup(); s.request.mockResolvedValueOnce({ id: 99, name: "New" });
  expect(await s.call("create_workspace", { name: "New", description: null })).toMatchObject({ created: true, id: 99 });
  await s.call("create_folder", { name: "Docs", parentId: null });
  expect(s.request.mock.calls[0]).toEqual(["/workspaces", { method: "POST", body: JSON.stringify({ name: "New", description: null }), signal: s.controller.signal }]);
  expect(s.request.mock.calls[1][0]).toBe("/workspaces/23/nodes");
  expect(s.context.workspace?.id).toBe(23);
  expect(JSON.parse(String(s.request.mock.calls[1][1]?.body))).toEqual({ name: "Docs", parentId: null, type: "FOLDER" });
  expect(await s.call("create_workspace", { name: "Second", description: null })).toMatchObject({ error: "WORKSPACE_ALREADY_CREATED" });
  expect(s.request).toHaveBeenCalledTimes(2);
});

it("does not retarget a workspace after an existing file has been opened", async () => {
  const s = setup(() => false);
  expect(await s.call("create_workspace", { name: "New", description: null })).toMatchObject({ error: "FILE_TASK_ACTIVE" });
  expect(s.request).not.toHaveBeenCalled();
});

it("creates full UTF-8 text by multipart upload and deduplicates identical successful calls within the run", async () => {
  const s = setup(), args = { name: "方案.md", parentId: 6, content: "# 计划\n你好\n" };
  const first = await s.call("create_document", args);
  expect(await s.call("create_document", args)).toEqual(first);
  expect(s.request).toHaveBeenCalledTimes(1);
  const [url, options] = s.request.mock.calls[0], form = options!.body as FormData;
  expect(url).toBe("/workspaces/23/files"); expect(options!.method).toBe("POST");
  expect(form.get("parentId")).toBe("6");
  expect((form.get("file") as File).name).toBe("方案.md");
  expect(await (form.get("file") as File).text()).toBe(args.content);
  expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "business-changed", workspaceId: 23 }));
});

it("creates cpp via the existing upload endpoint and deletes only the exact selected node version", async () => {
  const s = setup();
  expect(await s.call("create_document", { name: "hello.cpp", content: "int main(){}" })).toMatchObject({ saved: true });
  const form = s.request.mock.calls[0][1]!.body as FormData;
  expect((form.get("file") as File).name).toBe("hello.cpp");
  await s.call("delete_node", { nodeId: 45, rowVersion: 2 });
  expect(s.request.mock.calls[1][0]).toBe("/workspaces/23/nodes/45?rowVersion=2");
  expect(s.request.mock.calls[1][1]!.method).toBe("DELETE");
});

it("rejects unsupported types, paths, arbitrary authority, and oversized UTF-8 without uploading", async () => {
  const s = setup();
  for (const name of ["../a.md", "a.docx", "a/b.txt", "a\\b.csv"]) await expect(s.call("create_document", { name, parentId: null, content: "x" })).rejects.toThrow();
  await expect(s.call("create_folder", { name: "Docs", parentId: null, workspaceId: 88 })).rejects.toThrow();
  await expect(s.call("invite_member", { email: "b@example.test", role: "OWNER" })).rejects.toThrow();
  expect(await s.call("create_document", { name: "big.md", parentId: null, content: "中".repeat(23000) })).toMatchObject({ error: "FILE_TOO_LARGE" });
  expect(s.request).not.toHaveBeenCalled();
});

it("invites only the specified role/email via existing API and hides the invitation token", async () => {
  const s = setup(); s.request.mockResolvedValue({ id: 77, status: "PENDING", token: "private-invitation-token" });
  const result = await s.call("invite_member", { email: "bob@example.test", role: "VIEWER" });
  expect(result).toMatchObject({ created: true, invitationId: 77, status: "PENDING" });
  expect(JSON.stringify(result)).not.toContain("private-invitation-token");
  expect(s.request.mock.calls[0][0]).toBe("/workspaces/23/invitations");
  expect(JSON.parse(String(s.request.mock.calls[0][1]?.body))).toEqual({ email: "bob@example.test", role: "VIEWER", expiresInHours: 24 });
});

it("forwards the caller's exact optimistic version, preserving conflict/lock errors without a hidden retry", async () => {
  const s = setup(); s.request.mockRejectedValueOnce(new ApiError("DOCUMENT_VERSION_CONFLICT", 409, "conflict"));
  await expect(s.call("rename_node", { nodeId: 45, rowVersion: 2, name: "renamed.md" })).rejects.toMatchObject({ code: "DOCUMENT_VERSION_CONFLICT" });
  expect(s.request).toHaveBeenCalledTimes(1); expect(s.uncertain).not.toHaveBeenCalled();
  s.request.mockResolvedValueOnce({ id: 45, workspaceId: 23, rowVersion: 4 });
  await s.call("move_node", { nodeId: 45, rowVersion: 3, targetParentId: null });
  expect(s.request.mock.calls[1][0]).toBe("/workspaces/23/nodes/45/parent");
  expect(JSON.parse(String(s.request.mock.calls[1][1]?.body))).toEqual({ targetParentId: null, rowVersion: 3 });
});

it("stops writes after an ambiguous response instead of replaying a possibly committed mutation", async () => {
  const s = setup(); s.request.mockRejectedValueOnce(new Error("network dropped"));
  await expect(s.call("create_folder", { name: "Docs", parentId: null })).rejects.toThrow();
  expect(s.uncertain).toHaveBeenCalledOnce();
  expect(await s.call("create_folder", { name: "Docs", parentId: null })).toMatchObject({ error: "WRITE_UNCERTAIN" });
  expect(s.request).toHaveBeenCalledTimes(1);
});

it("does not call missing context a committed write, and refuses cancelled or changed identities", async () => {
  const s = setup(); s.context.workspace = null;
  await expect(s.call("create_folder", { name: "Docs", parentId: null })).rejects.toThrow();
  expect(s.uncertain).not.toHaveBeenCalled();
  s.currentUserId.mockReturnValue("18");
  await expect(s.call("create_workspace", { name: "New", description: null })).rejects.toThrow("SESSION_CHANGED");
  s.currentUserId.mockReturnValue("17"); s.controller.abort();
  await expect(s.call("create_workspace", { name: "New", description: null })).rejects.toThrow();
  expect(s.request).not.toHaveBeenCalled();
});
