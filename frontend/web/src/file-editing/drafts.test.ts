import "fake-indexeddb/auto";
import { expect, it } from "vitest";
import { FileDraftStore, draftBlob, type FileDraft } from "./drafts";
const draft = (revision: string): FileDraft => ({ id: "draft", revision, ownerId: "1", workspaceId: 2, nodeId: 3,
  name: "notes.txt", rowVersion: 4, updatedAt: Date.now(), source: "human", content: { kind: "text", text: revision, bom: true, crlf: true } });
it("survives reopening, isolates owners, and a stale acknowledgement cannot delete a newer edit", async () => {
  const name = crypto.randomUUID(), first = new FileDraftStore(name);
  await first.save(draft("first"));
  const reopened = new FileDraftStore(name);
  expect((await reopened.list("1"))[0].revision).toBe("first");
  expect(await reopened.list("2")).toEqual([]);
  await reopened.save(draft("newer")); await first.remove("draft", "first");
  expect((await new FileDraftStore(name).list("1"))[0].revision).toBe("newer");
  await reopened.remove("draft", "newer"); expect(await reopened.list("1")).toEqual([]);
});
it("coalesces queued edits and preserves text encoding on export", async () => {
  const store = new FileDraftStore(crypto.randomUUID());
  await Promise.all([store.save(draft("old")), store.save(draft("a\nb"))]);
  const stored = (await store.list("1"))[0];
  expect(stored.revision).toBe("a\nb");
  expect([...new Uint8Array(await (await draftBlob(stored.content)).arrayBuffer())]).toEqual([239,187,191,97,13,10,98]);
});
it("rejects oversized drafts without deleting already durable content", async () => {
  const name = crypto.randomUUID(), store = new FileDraftStore(name);
  await store.save(draft("small"));
  await expect(store.save(draft("x".repeat(21 * 1024 * 1024)))).rejects.toThrow("空间已满");
  expect((await new FileDraftStore(name).list("1"))[0].revision).toBe("small");
});
