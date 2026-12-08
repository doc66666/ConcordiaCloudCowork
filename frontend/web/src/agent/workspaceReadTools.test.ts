import { describe, expect, it, vi } from "vitest";
import { workspaceReadTools } from "./workspaceReadTools";
import { fileTools } from "./fileTools";
import { ApiError } from "../api";
import type { AgentContext, BusinessClient } from "./runtime";
import type { DocumentNode } from "../types";

function setup() {
  const context: AgentContext = { user: { id: 1, email: "a@example.test", displayName: "A" }, workspace: { id: 7, name: "Selected" } };
  const abort = new AbortController(), identity = vi.fn(() => "1"), emit = vi.fn();
  const node = { id: 11, workspaceId: 7, parentId: null, name: "notes.md", type: "FILE", path: "w7.n11", rowVersion: 2 } as DocumentNode;
  const request = vi.fn().mockImplementation(async (path: string) => path.endsWith("/read/nodes") ? [node] : new Blob(["abcdefghij"]));
  const client: BusinessClient = { currentUserId: identity, request: <T>(...args: Parameters<BusinessClient["request"]>) => request(...args) as Promise<T> };
  const execute = async (_name: string, action: () => Promise<unknown>) => JSON.stringify(await action());
  const tools = workspaceReadTools(context, abort.signal, client, execute);
  const invoke = async (name: string, args: unknown) => JSON.parse(await (tools.find(t => t.name === name)! as any).invoke(args));
  const read = (documents: unknown[] = [{ nodeId: 11 }]) => invoke("read_documents", { documents });
  return { context, abort, identity, emit, node, request, client, execute, invoke, read };
}
describe("workspace read tools", () => {
  it("reads without a lease and revalidates permission/version before serving a cached page", async () => {
    const s = setup();
    const first = await s.read([{ nodeId: 11, length: 4 }]);
    expect(first.documents[0]).toMatchObject({ text: "abcd", revision: "file:2", nextOffset: 4, cached: false });
    const second = await s.read([{ nodeId: 11, offset: 4, expectedRevision: "file:2", length: 4 }]);
    expect(second.documents[0]).toMatchObject({ text: "efgh", cached: true });
    expect(s.request.mock.calls.filter(([p]) => p.endsWith("/read/nodes"))).toHaveLength(2);
    expect(s.request.mock.calls.filter(([p]) => p.includes("/content?"))).toHaveLength(1);
    expect(s.request.mock.calls.some(([p]) => p.includes("edit-lease"))).toBe(false);
    s.request.mockRejectedValueOnce(new ApiError("WORKSPACE_NOT_FOUND", 404, "revoked"));
    await expect(s.read()).rejects.toMatchObject({ code: "WORKSPACE_NOT_FOUND" });
  });
  it("does not leak another space and never guesses missing or unsupported files", async () => {
    const s = setup();s.request.mockResolvedValueOnce([{ ...s.node, workspaceId: 8 }, { ...s.node, id: 12, name: "photo.png" }]);
    expect((await s.read([{ nodeId: 11 }, { nodeId: 12 }, { nodeId: 13 }])).documents.map((d: any) => d.error))
      .toEqual(["DOCUMENT_NOT_FOUND", "UNSUPPORTED_READ_FORMAT", "DOCUMENT_NOT_FOUND"]);
    expect(s.request).toHaveBeenCalledTimes(1);
    await expect(s.invoke("read_documents", { workspaceId: 8, documents: [{ nodeId: 11 }] })).rejects.toThrow();
  });
  it("rejects mixed versions during pagination and rereads updated files", async () => {
    const s = setup();await s.read();s.node.rowVersion = 3;
    expect((await s.read([{ nodeId: 11, offset: 3, expectedRevision: "file:2" }])).documents[0].error).toBe("READ_VERSION_CHANGED");
    const latest = await s.read();expect(latest.documents[0].revision).toBe("file:3");
    expect(s.request.mock.calls.filter(([p]) => p.includes("/content?"))).toHaveLength(2);
    expect((await s.read([{ nodeId: 11, offset: 1 }])).error).toBe("REVISION_REQUIRED");
  });
  it("reads a Yjs projection with its server watermark and refuses a changed continuation", async () => {
    const s = setup();s.node.type = "DOCUMENT";
    s.request.mockImplementation(async path => path.endsWith("/read/nodes") ? [s.node] : {
      text: "实时正文", offset: 0, nextOffset: null, totalCharacters: 4, revision: "yjs:epoch:9", serverSeq: "9" });
    expect((await s.read()).documents[0]).toMatchObject({ text: "实时正文", serverSeq: "9" });
    expect((await s.read([{ nodeId: 11, expectedRevision: "yjs:epoch:8" }])).documents[0]).toMatchObject({ error: "READ_VERSION_CHANGED" });
    expect(s.request.mock.calls.some(([p]) => p.includes("edit-lease") || p.includes("/files/"))).toBe(false);
  });
  it("bounds concurrent reads, keeps per-file failures, and checks cancellation", async () => {
    const s = setup();let inFlight = 0, peak = 0;
    const nodes = Array.from({ length: 6 }, (_, i) => ({ ...s.node, id: i + 1 }));
    s.request.mockImplementation(async path => {
      if (path.endsWith("/read/nodes")) return nodes;
      peak = Math.max(peak, ++inFlight);await new Promise(resolve => setTimeout(resolve, 5));inFlight--;
      if (path.includes("/files/2/")) throw new ApiError("DOCUMENT_VERSION_CONFLICT", 409, "changed");
      return new Blob(["ok"]);
    });
    const result = await s.read(nodes.map(n => ({ nodeId: n.id })));
    expect(peak).toBe(2);expect(result.documents.filter((d: any) => d.text === "ok")).toHaveLength(5);
    expect(result.documents[1].error).toBe("DOCUMENT_VERSION_CONFLICT");
    s.abort.abort();await expect(s.read()).rejects.toThrow();
  });
  it("fetches an entire subtree page in one request and rejects workspace overrides", async () => {
    const s = setup();s.request.mockResolvedValue({ items: [s.node], more: true, nextAfterId: 11 });
    expect(await s.invoke("list_tree", { parentId: null, query: "notes" })).toMatchObject({ more: true, workspaceId: 7 });
    expect(s.request.mock.calls[0][0]).toBe("/workspaces/7/read/tree?afterId=0&limit=100&query=notes");
    await expect(s.invoke("list_tree", { workspaceId: 8 })).rejects.toThrow();
  });
  it("editing after a read still locks and reloads newer bytes before exposing a draft", async () => {
    const s = setup();await s.read();
    s.node.rowVersion = 3;
    s.request.mockImplementation(async (path, options) => {
      if (path.endsWith("/read/nodes")) return [s.node];
      if (path.endsWith("/edit-lease")) return options?.method === "DELETE" ? true : { token: "fixture-lease", mode: "AGENT", expiresAt: new Date(Date.now() + 30000).toISOString() };
      if (path.includes("/content?")) return new Blob(["new server content"]);
      return s.node;
    });
    const files = fileTools({ context: s.context, signal: s.abort.signal, client: s.client, emit: s.emit, execute: s.execute, onLeaseLost: vi.fn() });
    try {
      const result = JSON.parse(await (files.tools.find(t => t.name === "open_file_for_edit")! as any).invoke({ nodeId: 11 }));
      expect(result).toMatchObject({ rowVersion: 3, text: "new server content" });
      expect(s.request.mock.calls.slice(-3).map(([p]) => p)).toEqual([
        "/workspaces/7/files/11/edit-lease", "/workspaces/7/files/11", "/workspaces/7/files/11/content?rowVersion=3&maxBytes=5242880"]);
    } finally { await files.dispose(); }
  });
  it("enforces batch budgets, UTF8 integrity and complete source size limits", async () => {
    const s = setup();
    expect((await s.read([{ nodeId: 11, length: 16000 }, { nodeId: 12, length: 16000 }, { nodeId: 13 }])).error).toBe("READ_BUDGET_EXCEEDED");
    expect(s.request).not.toHaveBeenCalled();
    s.request.mockImplementation(async path => path.endsWith("/read/nodes") ? [s.node] : new Blob([new Uint8Array([0xff, 0xfe])]));
    expect((await s.read()).documents[0].error).toBe("READ_FAILED");
    s.request.mockImplementation(async path => path.endsWith("/read/nodes") ? [s.node] : new Blob(["x".repeat(2 * 1024 * 1024 + 1)]));
    expect((await s.read()).documents[0].error).toBe("FILE_TOO_LARGE");
    s.identity.mockReturnValue("2");await expect(s.read()).rejects.toThrow("SESSION_CHANGED");
  });
});
