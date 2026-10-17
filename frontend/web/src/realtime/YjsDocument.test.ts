import { describe, it, expect, vi } from "vitest";
import * as Y from "yjs";
import { YjsDocument } from "./YjsDocument";
import { encodeUpdate, decodeUpdate } from "./binary";
import type { Outbox, PendingUpdate } from "./outbox";

class Store implements Outbox {
  rows = new Map<string, PendingUpdate>();
  async load(owner: string, documentId: string) { return [...this.rows.values()].filter(r => r.owner === owner && r.documentId === documentId); }
  async put(row: PendingUpdate) { this.rows.set(row.id, row); }
  async remove(ids: string[]) { for (const id of ids) this.rows.delete(id); }
}
async function ready(doc: YjsDocument) {
  await doc.receiveControl("SNAPSHOT_BEGIN", { serverSeq: "0", bytes: 2 });
  await doc.receiveControl("SNAPSHOT_CHUNK", { offset: 0, payload: "AAA=" });
  await doc.receiveControl("SNAPSHOT_END", { serverSeq: "0" });
  await doc.receiveControl("SYNC_READY", { serverSeq: "0" });
}
function serverUpdate(payload: Uint8Array, sequence: bigint) {
  const packet = encodeUpdate(10n, "123e4567-e89b-12d3-a456-426614174000", 1n, payload);
  packet[4] = 2; new DataView(packet.buffer).setBigInt64(24, sequence);
  return packet.buffer as ArrayBuffer;
}
describe("Yjs document recovery", () => {
  it("persists before send and only deletes pending data after archive acknowledgement", async () => {
    const store = new Store(), doc = new YjsDocument("10", "user-a", store);
    const sent: (string | Uint8Array)[] = [];
    try {
      await doc.initialize();
      doc.attach(message => { if (message instanceof Uint8Array) expect(store.rows.size).toBe(1); sent.push(message); });
      await ready(doc); doc.replaceText("Alpha");
      await vi.waitFor(() => expect(sent.filter(m => m instanceof Uint8Array)).toHaveLength(1));
      await doc.receiveControl("UPDATE_RECEIVED", { clientSeq: "1", serverSeq: "1" });
      expect(store.rows.size).toBe(1);
      await doc.receiveControl("PROGRESS", { head: "1", archivedSeq: "0" }); expect(store.rows.size).toBe(1);
      await doc.receiveControl("PROGRESS", { head: "1", archivedSeq: "1" });
      await vi.waitFor(() => expect(store.rows.size).toBe(0));
    } finally { doc.destroy(); }
  });
  it("recovers unarchived edits after reload, replays safely and never echoes remote updates", async () => {
    const store = new Store(), first = new YjsDocument("10", "user-a", store);
    await first.initialize(); first.attach(() => {}); await ready(first); first.replaceText("Alpha");
    await vi.waitFor(() => expect(store.rows.size).toBe(1)); first.destroy();
    const recovered = new YjsDocument("10", "user-a", store), sent: (string | Uint8Array)[] = [];
    let text = "";
    try {
      recovered.onChange = value => { text = value; };
      await recovered.initialize(); recovered.attach(m => sent.push(m)); await ready(recovered);
      expect(text).toBe("Alpha");
      const other = new Y.Doc(); other.getText("content").insert(0, "Beta");
      const update = serverUpdate(Y.encodeStateAsUpdate(other), 1n);
      recovered.receiveBinary(update); recovered.receiveBinary(update);
      await recovered.receiveControl("PROGRESS", { head: "0", archivedSeq: "0" });
      expect(text).toContain("Alpha"); expect(text).toContain("Beta");
      expect(sent.filter(m => m instanceof Uint8Array)).toHaveLength(1);
      expect(() => recovered.receiveBinary(serverUpdate(Y.encodeStateAsUpdate(other), 3n))).toThrow("缺口");
      await recovered.receiveControl("UPDATE_RECEIVED", { clientSeq: "1", serverSeq: "2" });
      await recovered.receiveControl("PROGRESS", { head: "2", archivedSeq: "2" });
      await vi.waitFor(() => expect(store.rows.size).toBe(0));
      other.destroy();
    } finally { recovered.destroy(); }
  });
  it("does not restore another user's pending content", async () => {
    const store = new Store();
    store.rows.set("private", { id: "private", owner: "user-a", documentId: "10", clientId: "x", clientSeq: "1", payload: new Uint8Array([0,0]), sourceIds: [] });
    const doc = new YjsDocument("10", "user-b", store);
    try { await doc.initialize(); expect(store.rows.size).toBe(1); }
    finally { doc.destroy(); }
  });
  it("validates binary CRC and preserves long sequence precision", () => {
    const packet = serverUpdate(new Uint8Array([0,0]), 9007199254740993n);
    expect(decodeUpdate(packet,10n).sequence).toBe(9007199254740993n);
    new Uint8Array(packet)[64] ^= 1;
    expect(() => decodeUpdate(packet,10n)).toThrow("校验");
  });
});
