import { afterEach, expect, it, vi } from "vitest";
import * as Y from "yjs";
import { fileTools } from "./fileTools";
import type { BusinessClient } from "./runtime";
const sessions: ReturnType<typeof fileTools>[] = [];
afterEach(async () => { for (const session of sessions.splice(0)) await session.dispose(); });
it("edits existing DOCUMENT C++ through a fresh locked Yjs snapshot and sends a valid delta, never attachment replacement", async () => {
  const original = new Y.Doc(); original.getText("content").insert(0, "old cpp");
  const replica = new Y.Doc(); Y.applyUpdate(replica, Y.encodeStateAsUpdate(original));
  const node = { id: 12, workspaceId: 5, name: "test.cpp", type: "DOCUMENT", rowVersion: 0 };
  const request = vi.fn(async (path: string, options?: RequestInit) => {
    if (path.endsWith("/read/nodes")) return [node];
    if (path.includes("edit-lease")) return { token: "private-lease", expiresAt: new Date(Date.now()+30000).toISOString() };
    if (path.includes("edit-content?") ) return { payload: Buffer.from(Y.encodeStateAsUpdate(original)).toString("base64"), generation: "epoch", serverSeq: "12" };
    const body = JSON.parse(String(options?.body));
    expect(body).toMatchObject({ token: "private-lease", serverSeq: "12", generation: "epoch" });
    Y.applyUpdate(replica, Buffer.from(body.payload, "base64"));
    return { accepted: true, durable: true };
  });
  const s = fileTools({ context: { user: { id: 7, email: "a@example.test", displayName: "A" }, workspace: { id: 5, name: "test" } },
    signal: new AbortController().signal, emit: vi.fn(), execute: async (_, action) => JSON.stringify(await action()),
    client: { currentUserId: () => "7", request } as BusinessClient, onLeaseLost: vi.fn() }); sessions.push(s);
  const call = async (name: string, args = {}) => JSON.parse(await (s.tools.find(t => t.name === name)! as any).invoke(args));
  expect(await call("open_file_for_edit", { nodeId: 12 })).toMatchObject({ format: "text", text: "old cpp", type: "DOCUMENT" });
  expect(request.mock.calls[1][0]).toBe("/workspaces/5/documents/12/edit-lease");
  await call("write_file", { content: '#include <iostream>\nint main() { std::cout << "Hello"; }\n' });
  expect(original.getText("content").toString()).toBe("old cpp");
  expect(await call("save_file")).toMatchObject({ saved: true, id: 12 });
  expect(replica.getText("content").toString()).toContain("std::cout");
  expect(request.mock.calls.some(([path]) => path.includes("/files/"))).toBe(false);
  original.destroy(); replica.destroy();
});
