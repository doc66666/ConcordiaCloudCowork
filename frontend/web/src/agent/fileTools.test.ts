import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "../api";
import type { DocumentNode } from "../types";
import { fileTools, MAX_AGENT_FILE_BYTES } from "./fileTools";
import type { AgentContext, AgentEvent, BusinessClient } from "./runtime";

const context: AgentContext = { user: { id: 7, email: "user@example.test", displayName: "User" }, workspace: { id: 9, name: "Team" } };
const node: DocumentNode = { id: 13, workspaceId: 9, parentId: null, name: "notes.md", type: "FILE", path: "w9.n13", rowVersion: 2,
  createdBy: 7, createdAt: "2026-10-28", updatedAt: "2026-10-28" };
const token = "11111111-2222-4333-8444-555555555555";
const sessions: ReturnType<typeof fileTools>[] = [];
function setup(content: Blob = new Blob(["old text\n"])) {
  const abort = new AbortController(), emit = vi.fn<(e: AgentEvent) => void>(), lost = vi.fn(() => abort.abort()), uncertain = vi.fn();
  const identity = vi.fn(() => "7");
  const lease = () => ({ token, expiresAt: new Date(Date.now() + 30000).toISOString(), mode: "AGENT" });
  const transport = vi.fn<BusinessClient["request"]>(async <T>(path: string, options: RequestInit = {}) => {
    if (path.endsWith("/read/nodes")) return [node] as T;
    if (path.includes("edit-lease")) return (options.method === "DELETE" ? true : lease()) as T;
    if (path.includes("/content?")) return (options.method === "PUT" ? { ...node, rowVersion: 3 } : content) as T;
    return node as T;
  });
  const client: BusinessClient = { request: <T>(...args: Parameters<BusinessClient["request"]>) => transport(...args) as Promise<T>, currentUserId: identity };
  const session = fileTools({ context, signal: abort.signal, emit, client, execute: async (_name, action) => JSON.stringify(await action()), onLeaseLost: lost, onSaveUncertain: uncertain });
  sessions.push(session);
  const invoke = async (name: string, args: Record<string, unknown> = {}) => {
    // Models provide untyped JSON; exercise runtime schema checks without narrowing it in this harness.
    const selected = session.tools.find(t => t.name === name)! as { invoke(input: unknown): Promise<string> };
    return JSON.parse(await selected.invoke(args));
  };
  return { session, invoke, abort, emit, lost, uncertain, identity, transport, lease };
}
afterEach(async () => { for (const session of sessions.splice(0)) await session.dispose(); vi.useRealTimers(); });

describe("agent local file editing", () => {
  it("rewrites the whole downloaded document locally without search text, then uploads exactly once", async () => {
    const s = setup(new Blob(["\uFEFFrepeat repeat\r\nold\r\n"]));
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    const calls = s.transport.mock.calls.length;
    expect(await s.invoke("write_file", { content: "# 完整改写\n新的段落\n" })).toMatchObject({ changed: true, saved: false });
    expect(s.transport).toHaveBeenCalledTimes(calls);
    await s.invoke("save_file");
    const upload = s.transport.mock.calls.find(([, o]) => o?.method === "PUT" && o.body instanceof FormData)!;
    const bytes = await ((upload[1]!.body as FormData).get("file") as File).arrayBuffer();
    expect([...new Uint8Array(bytes).slice(0, 3)]).toEqual([239, 187, 191]);
    expect(new TextDecoder().decode(bytes)).toBe("# 完整改写\r\n新的段落\r\n");
    expect(s.transport.mock.calls.at(-1)![1]!.method).toBe("DELETE");
    expect(await s.invoke("write_file", { content: "again" })).toMatchObject({ error: "FILE_EDIT_FINISHED" });
  });

  it("full rewrite requires a downloaded file and live lock, enforces bounds and keeps a cancelled draft", async () => {
    const s = setup();
    expect(await s.invoke("write_file", { content: "x" })).toMatchObject({ error: "NO_OPEN_FILE" });
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    expect(await s.invoke("write_file", { content: "中".repeat(23000) })).toMatchObject({ error: "FILE_TOO_LARGE" });
    await s.invoke("write_file", { content: "new full content" });
    s.abort.abort();
    await expect(s.invoke("save_file")).rejects.toThrow();
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "modified", text: "new full content" }));
    expect(s.transport.mock.calls.some(([, o]) => o?.body instanceof FormData)).toBe(false);
  });

  it("full rewrite and repeat upload are refused after an uncertain save", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("write_file", { content: "new" });
    s.transport.mockRejectedValueOnce(new Error("offline"));
    await expect(s.invoke("save_file")).rejects.toThrow();
    expect(await s.invoke("write_file", { content: "again" })).toMatchObject({ error: "SAVE_UNCERTAIN" });
    expect(await s.invoke("save_file")).toMatchObject({ error: "SAVE_UNCERTAIN" });
  });
  it("acquires before downloading, edits locally, then saves with token+version and preserves BOM/CRLF", async () => {
    const s = setup(new Blob(["\uFEFFold text\r\nsecond line\r\n"]));
    const opened = await s.invoke("open_file_for_edit", { nodeId: 13 });
    expect(opened).toMatchObject({ id: 13, text: "old text\nsecond line\n", rowVersion: 2 });
    expect(JSON.stringify(opened)).not.toContain(token);
    expect(s.transport.mock.calls.map(([url]) => url)).toEqual([
      "/workspaces/9/read/nodes", "/workspaces/9/files/13/edit-lease", "/workspaces/9/files/13", "/workspaces/9/files/13/content?rowVersion=2&maxBytes=5242880",
    ]);
    expect(JSON.parse(String(s.transport.mock.calls[1][1]?.body))).toMatchObject({ mode: "AGENT", clientId: expect.any(String) });
    const calls = s.transport.mock.calls.length;
    expect(await s.invoke("replace_file_text", { oldText: "old text", newText: "new text" })).toMatchObject({ changed: true, saved: false });
    expect(s.transport.mock.calls).toHaveLength(calls);
    expect(await s.invoke("save_file")).toMatchObject({ saved: true, rowVersion: 3 });
    const upload = s.transport.mock.calls.find(([path, options]) => path.includes("/content?") && options?.method === "PUT")!;
    expect(upload[0]).toBe(`/workspaces/9/files/13/content?rowVersion=2&leaseToken=${token}`);
    const uploaded = (upload[1]?.body as FormData).get("file") as File;
    expect(uploaded.name).toBe("notes.md");
    const bytes = new Uint8Array(await uploaded.arrayBuffer());
    expect([...bytes.slice(0, 3)]).toEqual([239, 187, 191]);
    expect(new TextDecoder().decode(bytes)).toBe("new text\r\nsecond line\r\n");
    expect(s.emit).toHaveBeenCalledWith({ type: "file-saved", node: { ...node, rowVersion: 3 } });
    expect(s.emit.mock.calls.filter(([e]) => e.type === "draft").map(([e]) => e.type === "draft" && e.state)).toEqual(["loaded", "modified", "uncertain", "saved"]);
    // The lock is released before the tool returns, not after model final-answer generation.
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("DELETE");
    const completedCalls = s.transport.mock.calls.length;
    expect(await s.invoke("replace_file_text", { oldText: "new", newText: "again" })).toMatchObject({ error: "FILE_EDIT_FINISHED" });
    expect(await s.invoke("save_file")).toMatchObject({ error: "FILE_EDIT_FINISHED" });
    expect(await s.invoke("open_file_for_edit", { nodeId: 14 })).toMatchObject({ error: "FILE_EDIT_FINISHED" });
    expect(s.transport).toHaveBeenCalledTimes(completedCalls);
    await s.session.dispose();
    expect(s.transport).toHaveBeenCalledTimes(completedCalls);
    expect(s.transport.mock.calls.at(-1)?.[0]).toBe(`/workspaces/9/files/13/edit-lease?token=${token}`);
  });

  it("does not download or write when an active human prevents the lock", async () => {
    const s = setup(); s.transport.mockRejectedValueOnce(new ApiError("FILE_EDIT_BUSY", 409, "busy"));
    await expect(s.invoke("open_file_for_edit", { nodeId: 13 })).rejects.toMatchObject({ code: "FILE_EDIT_BUSY" });
    expect(s.transport).toHaveBeenCalledTimes(1);
    expect(s.emit).not.toHaveBeenCalled();
  });

  it("rejects model identity/URL overrides before any business request", async () => {
    const s = setup();
    for (const args of [{ nodeId: -1 }, { nodeId: 13, workspaceId: 99 }, { nodeId: 13, url: "https://outside.example" }])
      await expect(s.invoke("open_file_for_edit", args)).rejects.toThrow();
    expect(s.transport).not.toHaveBeenCalled();
  });

  it("does not allow a second file in one run or apply ambiguous text replacement", async () => {
    const s = setup(new Blob(["repeat repeat"]));
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    const count = s.transport.mock.calls.length;
    expect(await s.invoke("open_file_for_edit", { nodeId: 14 })).toMatchObject({ error: "FILE_ALREADY_OPEN" });
    expect(await s.invoke("replace_file_text", { oldText: "repeat", newText: "new" })).toMatchObject({ error: "TEXT_NOT_UNIQUE" });
    expect(await s.invoke("replace_file_text", { oldText: "", newText: "replace everything" })).toMatchObject({ error: "TEXT_NOT_UNIQUE" });
    expect(await s.invoke("save_file")).toMatchObject({ changed: false });
    expect(s.transport).toHaveBeenCalledTimes(count);
  });

  it("can fill an empty file without pretending a nonempty search matched", async () => {
    const s = setup(new Blob([])); await s.invoke("open_file_for_edit", { nodeId: 13 });
    expect(await s.invoke("replace_file_text", { oldText: "", newText: "new document" })).toMatchObject({ changed: true });
  });

  it("opens C++ text and supports explicit byte replacement for binary attachments", async () => {
    const s = setup(new Blob([new Uint8Array([255, 254, 1])]));
    expect(await s.invoke("open_file_for_edit", { nodeId: 13 })).toMatchObject({ format: "base64", content: "//4B" });
    expect(await s.invoke("write_file", { content: "description" })).toMatchObject({ error: "FORMAT_MISMATCH" });
    expect(await s.invoke("write_file", { content: "AQID", format: "base64" })).toMatchObject({ changed: true });
    expect(await s.invoke("save_file")).toMatchObject({ saved: true });
  });

  it.each([
    [new Blob(["a".repeat(MAX_AGENT_FILE_BYTES + 1)]), "FILE_TOO_LARGE"],
    [new Blob(["a".repeat(32001)]), "FILE_TOO_LARGE"],
  ])("rejects invalid or oversized content rather than truncating", async (content, code) => {
    const s = setup(content); expect(await s.invoke("open_file_for_edit", { nodeId: 13 })).toMatchObject({ error: code });
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("DELETE");
    expect(s.emit).not.toHaveBeenCalled();
  });

  it("releases a late lock grant after cancellation without starting the download", async () => {
    const s = setup();
    s.transport.mockResolvedValueOnce([node]).mockImplementationOnce(async <T>() => { s.abort.abort(); return s.lease() as T; });
    await expect(s.invoke("open_file_for_edit", { nodeId: 13 })).rejects.toMatchObject({ name: "AbortError" });
    expect(s.transport).toHaveBeenCalledTimes(3);
    expect(s.transport.mock.calls[2][1]?.method).toBe("DELETE");
    expect(s.transport.mock.calls[2][1]?.signal?.aborted).toBe(false);
  });

  it("keeps local draft but issues no upload after cancellation", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("replace_file_text", { oldText: "old", newText: "new" });
    const count = s.transport.mock.calls.length; s.abort.abort();
    await expect(s.invoke("save_file")).rejects.toMatchObject({ name: "AbortError" });
    expect(s.transport).toHaveBeenCalledTimes(count);
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", text: "new text\n", state: "modified" }));
  });

  it("does not retry uncertain saves or continue editing after a failed publication", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("replace_file_text", { oldText: "old", newText: "new" });
    s.transport.mockRejectedValueOnce(new Error("lost reply"));
    await expect(s.invoke("save_file")).rejects.toThrow("lost reply");
    expect(s.uncertain).toHaveBeenCalledOnce();
    const count = s.transport.mock.calls.length;
    expect(await s.invoke("save_file")).toMatchObject({ error: "SAVE_UNCERTAIN" });
    expect(await s.invoke("replace_file_text", { oldText: "new", newText: "again" })).toMatchObject({ error: "SAVE_UNCERTAIN" });
    expect(s.transport).toHaveBeenCalledTimes(count);
    expect(s.emit).not.toHaveBeenCalledWith(expect.objectContaining({ type: "file-saved" }));
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "uncertain", text: "new text\n" }));
  });

  it("preserves exact text draft bytes and the original backup before any upload", async () => {
    const original = new Blob(["\uFEFFbefore\r\n"]), s = setup(original);
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("write_file", { content: "after\n" });
    const event = s.emit.mock.calls.map(([e]) => e).reverse().find(e => e.type === "draft" && e.state === "modified");
    if (event?.type !== "draft") throw new Error("Missing draft");
    expect(await event.blob!.arrayBuffer()).toEqual(await new Blob(["\uFEFFafter\r\n"]).arrayBuffer());
    expect(await event.original!.arrayBuffer()).toEqual(await original.arrayBuffer());
    expect(s.transport.mock.calls.some(([, o]) => o?.body instanceof FormData)).toBe(false);
  });

  it("blocks malformed CSV at the upload boundary and allows a corrected local draft", async () => {
    const s = setup(new Blob(['编号,内容\n001,草稿\n']));
    s.transport.mockResolvedValueOnce([node]).mockResolvedValueOnce(s.lease()).mockResolvedValueOnce({ ...node, name: "notes.csv" });
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("write_file", { content: '编号,内容\n001,"unterminated' });
    expect(await s.invoke("save_file")).toMatchObject({ error: "INVALID_CSV" });
    expect(s.transport.mock.calls.some(([, o]) => o?.body instanceof FormData)).toBe(false);
    expect(s.uncertain).not.toHaveBeenCalled();
    await s.invoke("write_file", { content: '编号,内容\n001,"a,b"\n' });
    expect(await s.invoke("save_file")).toMatchObject({ saved: true });
  });

  it("cancellation during upload leaves an uncertain draft and releases with a fresh signal", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("replace_file_text", { oldText: "old", newText: "new" });
    s.transport.mockImplementationOnce(async () => { s.abort.abort(); throw new DOMException("Aborted", "AbortError"); });
    await expect(s.invoke("save_file")).rejects.toMatchObject({ name: "AbortError" });
    await s.session.dispose();
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "uncertain" }));
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("DELETE");
    expect(s.transport.mock.calls.at(-1)?.[1]?.signal?.aborted).toBe(false);
  });

  it("rejects requests after login identity changes and does not release using another user", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    const count = s.transport.mock.calls.length; s.identity.mockReturnValue("8");
    await expect(s.invoke("replace_file_text", { oldText: "old", newText: "new" })).rejects.toThrow("SESSION_CHANGED");
    await s.session.dispose(); expect(s.transport).toHaveBeenCalledTimes(count);
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "notice", message: expect.stringContaining("租约到期") }));
  });

  it("renews on the short server lease schedule and aborts after renewal failure", async () => {
    vi.useFakeTimers(); const s = setup();
    s.transport.mockResolvedValueOnce([node]).mockResolvedValueOnce({ ...s.lease(), expiresAt: new Date(Date.now() + 3000).toISOString() });
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("replace_file_text", { oldText: "old", newText: "new" });
    s.transport.mockRejectedValueOnce(new ApiError("FILE_EDIT_LEASE_LOST", 409, "lost"));
    await vi.advanceTimersByTimeAsync(1000);
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("PUT");
    expect(s.lost).toHaveBeenCalledOnce(); expect(s.abort.signal.aborted).toBe(true);
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "lease-lost" }));
  });

  it("reports cleanup failure instead of claiming an exclusive lock was released", async () => {
    const s = setup(); await s.invoke("open_file_for_edit", { nodeId: 13 });
    s.transport.mockRejectedValueOnce(new Error("offline")); await s.session.dispose();
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "notice", message: expect.stringContaining("未确认编辑许可已释放") }));
  });

  it("ignores an old renewal failure arriving after a confirmed save released its lease", async () => {
    vi.useFakeTimers(); const s = setup();
    await s.invoke("open_file_for_edit", { nodeId: 13 });
    await s.invoke("replace_file_text", { oldText: "old", newText: "new" });
    let rejectRenew!: (error: Error) => void;
    s.transport.mockImplementationOnce(() => new Promise((_resolve, reject) => { rejectRenew = reject; }));
    await vi.advanceTimersByTimeAsync(10000);
    expect(s.transport.mock.calls.at(-1)?.[0]).toBe("/workspaces/9/files/13/edit-lease");
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("PUT");
    expect(await s.invoke("save_file")).toMatchObject({ saved: true, rowVersion: 3 });
    expect(s.transport.mock.calls.at(-1)?.[1]?.method).toBe("DELETE");
    rejectRenew(new ApiError("FILE_EDIT_LEASE_LOST", 409, "already released"));
    await vi.advanceTimersByTimeAsync(0);
    expect(s.lost).not.toHaveBeenCalled();
    expect(s.abort.signal.aborted).toBe(false);
    expect(s.emit).not.toHaveBeenCalledWith(expect.objectContaining({ type: "notice" }));
    expect(s.emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "saved" }));
  });
});
import "fake-indexeddb/auto";
