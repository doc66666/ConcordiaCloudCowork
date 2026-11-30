import { describe, it, expect, vi } from "vitest";
import * as Y from "yjs";
import { YjsDocument } from "./YjsDocument";
import { encodeUpdate, decodeUpdate } from "./binary";
import type { Outbox, PendingUpdate, DocumentCheckpoint, RecoveryDraft } from "./outbox";

class Store implements Outbox {
  rows = new Map<string, PendingUpdate>();
  checkpoints = new Map<string, DocumentCheckpoint>();
  drafts = new Map<string, RecoveryDraft>();
  async loadCheckpoint(owner: string, documentId: string) { return this.checkpoints.get(owner+":"+documentId); }
  async saveCheckpoint(row: DocumentCheckpoint) { this.checkpoints.set(row.id,row); }
  async saveDraft(row: RecoveryDraft) { this.drafts.set(row.id,row); }
  async loadDrafts(owner: string, documentId: string) { return [...this.drafts.values()].filter(r=>r.owner===owner&&r.documentId===documentId); }
  async load(owner: string, documentId: string) { return [...this.rows.values()].filter(r => r.owner === owner && r.documentId === documentId); }
  async put(row: PendingUpdate) { this.rows.set(row.id, row); }
  async remove(ids: string[]) { for (const id of ids) this.rows.delete(id); }
}
async function ready(doc: YjsDocument, recoveryId="0") {
  await doc.receiveControl("SNAPSHOT_BEGIN", { serverSeq: "0", bytes: 2, recoveryId });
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
  it("applies separated editor edits in one Yjs update without replacing the middle", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store);let text="";doc.onChange=v=>text=v;
    try {
      await doc.initialize();doc.attach(()=>{});await ready(doc);doc.replaceText("abc-共同编辑-xyz");
      await vi.waitFor(()=>expect(store.rows.size).toBe(1));
      doc.applyEdits([{from:0,to:3,insert:"ABC"},{from:9,to:12,insert:"XYZ"}]);
      expect(text).toBe("ABC-共同编辑-XYZ");
      await vi.waitFor(()=>expect(store.rows.size).toBe(2));
      expect(()=>doc.applyEdits([{from:0,to:999,insert:"bad"}])).toThrow();
      expect(text).toBe("ABC-共同编辑-XYZ");
    } finally {doc.destroy();}
  });
  it("ignores an interrupted snapshot completion instead of replacing a newer local draft", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store);let text="";doc.onChange=v=>text=v;
    try {
      await doc.initialize();doc.attach(()=>{});await ready(doc);doc.replaceText("keep");
      await vi.waitFor(()=>expect(store.rows.size).toBe(1));
      let release!:()=>void;
      vi.spyOn(store,"saveDraft").mockImplementation(()=>new Promise(resolve=>{release=resolve;}));
      const switching=ready(doc,"123e4567-e89b-12d3-a456-426614174111");
      await vi.waitFor(()=>expect(release).toBeDefined());doc.disconnect();release();await switching;
      expect(text).toBe("keep");expect(store.rows.size).toBe(1);
    } finally {doc.destroy();}
  });
  it("keeps editing offline and replays after a normal reconnect", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store),send=vi.fn();
    try {
      await doc.initialize();doc.attach(send);await ready(doc);doc.disconnect();send.mockClear();
      doc.replaceText("offline text");await vi.waitFor(()=>expect(store.rows.size).toBe(1));
      expect(send).not.toHaveBeenCalled();
      doc.attach(send);await ready(doc);
      expect(send.mock.calls.filter(([m])=>m instanceof Uint8Array)).toHaveLength(1);
    } finally {doc.destroy();}
  });
  it("quarantines an old epoch draft before switching and never sends it into the recovered document", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store),send=vi.fn(),notice=vi.fn();
    let visible="";doc.onChange=text=>visible=text;doc.onRecovery=notice;
    try {
      await doc.initialize();doc.attach(send);await ready(doc);doc.replaceText("do not lose this");
      await vi.waitFor(()=>expect(store.rows.size).toBe(1));doc.disconnect();doc.attach(send);send.mockClear();
      await ready(doc,"123e4567-e89b-12d3-a456-426614174111");
      expect(visible).toBe("");expect(store.rows.size).toBe(0);
      expect([...store.drafts.values()].some(d=>d.text==="do not lose this")).toBe(true);
      expect(send.mock.calls.some(([m])=>m instanceof Uint8Array)).toBe(false);expect(notice).toHaveBeenCalled();
      doc.replaceText("new work");await vi.waitFor(()=>expect(store.rows.size).toBe(1));
      expect([...store.rows.values()][0].recoveryId).toBe("123e4567-e89b-12d3-a456-426614174111");
    } finally {doc.destroy();}
  });
  it("does not discard old updates or text when draft backup fails", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store);let text="";doc.onChange=v=>text=v;
    try {
      await doc.initialize();doc.attach(()=>{});await ready(doc);doc.replaceText("precious");
      await vi.waitFor(()=>expect(store.rows.size).toBe(1));
      vi.spyOn(store,"saveDraft").mockRejectedValue(new Error("quota exceeded"));
      await expect(ready(doc,"123e4567-e89b-12d3-a456-426614174111")).rejects.toThrow("quota");
      expect(store.rows.size).toBe(1);expect(text).toBe("precious");
    } finally {doc.destroy();}
  });
  it("reloads the baseline and scopes cached checkpoints and recovery drafts by account", async () => {
    const store=new Store(),first=new YjsDocument("10","8",store);
    await first.initialize();first.attach(()=>{});await ready(first);first.replaceText("cached");
    await vi.waitFor(()=>expect(store.rows.size).toBe(1));first.destroy();
    await vi.waitFor(()=>expect(store.checkpoints.get("8:10")?.payload.length).toBeGreaterThan(2));
    const mine=new YjsDocument("10","8",store),other=new YjsDocument("10","9",store);let own="",foreign="";
    mine.onChange=v=>own=v;other.onChange=v=>foreign=v;
    try {await mine.initialize();await other.initialize();expect(own).toBe("cached");expect(foreign).toBe("");}
    finally {mine.destroy();other.destroy();}
  });
  it("stops new local mutations after a storage error or permission loss", async () => {
    const store=new Store(),doc=new YjsDocument("10","8",store);doc.onFailure=vi.fn();
    try {
      await doc.initialize();doc.attach(()=>{});await ready(doc);doc.setWriteAllowed(false);
      expect(()=>doc.replaceText("forbidden")).toThrow();doc.setWriteAllowed(true);
      vi.spyOn(store,"put").mockRejectedValue(new Error("disk full"));doc.replaceText("keep visible");
      await vi.waitFor(()=>expect(doc.onFailure).toHaveBeenCalled());
      expect(()=>doc.replaceText("more")).toThrow();
    } finally {doc.destroy();}
  });
  it("coalesces cursor changes without persisting them and clears presence on disconnect", async () => {
    vi.useFakeTimers();
    const store=new Store(),doc=new YjsDocument("10","8",store);
    const messages: string[]=[];
    const presence=vi.fn();doc.onPresence=presence;
    try {
      await doc.initialize();doc.attach(message=>{if(typeof message==="string")messages.push(message);});
      const self="123e4567-e89b-12d3-a456-426614174002";
      await doc.receiveControl("HELLO",{connectionId:self,features:["document-presence"]});await ready(doc);
      for(let i=0;i<20;i++)doc.setSelection(0,0);
      expect(messages.map(m=>JSON.parse(m)).filter(m=>m.type==="PRESENCE_UPDATE")).toHaveLength(0);
      await vi.advanceTimersByTimeAsync(100);
      const updates=messages.map(m=>JSON.parse(m)).filter(m=>m.type==="PRESENCE_UPDATE");
      expect(updates).toHaveLength(1);expect(Object.keys(updates[0].data).sort()).toEqual(["anchor","head"]);
      expect(store.rows.size).toBe(0);
      await doc.receiveControl("PRESENCE_SNAPSHOT",{documentId:"10",available:true,capacityReached:false,leaseMs:600,
        participants:[{connectionId:self,userId:"8",clientInstanceId:doc.clientId,...updates[0].data}]});
      expect(presence.mock.lastCall?.[0][0]).toMatchObject({userId:"8",self:true,start:0,end:0});
      await doc.receiveControl("PRESENCE_SNAPSHOT",{documentId:"11",available:true,participants:[]});
      expect(presence.mock.lastCall?.[0]).toHaveLength(1);
      await vi.advanceTimersByTimeAsync(3000);
      expect(presence.mock.lastCall).toEqual([[],false,false]);
      doc.disconnect();expect(presence.mock.lastCall).toEqual([[],false,false]);
      expect(store.rows.size).toBe(0);
    } finally {doc.destroy();vi.useRealTimers();}
  });
  it("does not send presence when the server has not negotiated the feature", async () => {
    vi.useFakeTimers();const doc=new YjsDocument("10","8",new Store());const send=vi.fn();
    try {
      await doc.initialize();doc.attach(send);await ready(doc);doc.setSelection(0,0);
      await vi.advanceTimersByTimeAsync(4000);
      expect(send.mock.calls.some(([message])=>typeof message==="string"&&JSON.parse(message).type==="PRESENCE_UPDATE")).toBe(false);
    } finally {doc.destroy();vi.useRealTimers();}
  });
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
