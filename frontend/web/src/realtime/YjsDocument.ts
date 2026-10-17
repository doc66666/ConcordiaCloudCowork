import * as Y from "yjs";
import { decodeUpdate, encodeUpdate } from "./binary";
import { IndexedDbOutbox, type Outbox, type PendingUpdate } from "./outbox";

const REMOTE = Symbol("server");
type Pending = PendingUpdate & { receivedSeq?: bigint };
export class YjsDocument {
  readonly clientId = crypto.randomUUID();
  private doc = new Y.Doc();
  private sequence = 0n;
  private nextClientSeq = 1n;
  private pending: Pending[] = [];
  private persisting = 0;
  private ready = false;
  private sending: string | null = null;
  private sentAt = 0;
  private archived = 0n;
  private snapshot?: { seq: bigint; bytes: Uint8Array; offset: number };
  private writes: Promise<void> = Promise.resolve();
  private disposed = false;
  private polling?: ReturnType<typeof setInterval>;
  private socketSend: ((message: string | Uint8Array) => void) | null = null;
  onChange: (text: string, pending: number, ready: boolean) => void = () => {};
  onFailure: (error: Error) => void = () => {};
  constructor(readonly documentId: string, readonly owner: string, private store: Outbox = new IndexedDbOutbox()) {
    this.observe();
  }
  async initialize() {
    const old = await this.store.load(this.owner, this.documentId);
    if (this.disposed) return;
    // 新标签页也能恢复上次遗留的日志。新的传输身份不改变 Yjs 内部身份，因此重复恢复仍幂等。
    for (const row of old) {
      Y.applyUpdate(this.doc, row.payload, REMOTE);
      await this.enqueue(row.payload, [row.id, ...(row.sourceIds ?? [])]);
    }
    this.emit();
  }
  attach(send: (message: string | Uint8Array) => void) {
    this.disconnect(); this.socketSend = send;
    this.polling = setInterval(() => {
      if (this.ready) this.control("APPLIED", { serverSeq: this.sequence.toString() });
      if (this.sending && Date.now() - this.sentAt > 10000) this.fail(new Error("更新确认超时，需要重连"));
    }, 3000);
  }
  disconnect() {
    if (this.polling) clearInterval(this.polling);
    this.socketSend = null; this.ready = false; this.sending = null; this.archived = 0n;
    for (const row of this.pending) delete row.receivedSeq;
    this.emit();
  }
  destroy() { this.disposed = true; this.disconnect(); this.doc.destroy(); }
  replaceText(value: string) {
    if (!this.ready) throw new Error("尚未完成同步");
    const text = this.doc.getText("content"), before = text.toString();
    let prefix = 0, suffix = 0;
    while (prefix < before.length && prefix < value.length && before[prefix] === value[prefix]) prefix++;
    while (suffix < before.length - prefix && suffix < value.length - prefix &&
           before[before.length - suffix - 1] === value[value.length - suffix - 1]) suffix++;
    this.doc.transact(() => {
      if (before.length - prefix - suffix) text.delete(prefix, before.length - prefix - suffix);
      const insert = value.slice(prefix, value.length - suffix);
      if (insert) text.insert(prefix, insert);
    });
  }
  receiveBinary(buffer: ArrayBuffer) {
    const update = decodeUpdate(buffer, BigInt(this.documentId));
    if (update.sequence <= this.sequence) return;
    if (update.sequence !== this.sequence + 1n) throw new Error("检测到更新缺口，需要重连补齐");
    Y.applyUpdate(this.doc, update.payload, REMOTE);
    this.sequence = update.sequence;
    this.control("APPLIED", { serverSeq: this.sequence.toString() }); this.emit();
  }
  async receiveControl(type: string, data: Record<string, unknown>) {
    if (type === "SNAPSHOT_BEGIN") {
      const size = Number(data.bytes);
      if (!Number.isInteger(size) || size < 2 || size > 8 * 1024 * 1024) throw new Error("快照大小无效");
      this.ready = false;
      this.snapshot = { seq: BigInt(String(data.serverSeq)), bytes: new Uint8Array(size), offset: 0 };
    } else if (type === "SNAPSHOT_CHUNK") {
      const state = this.snapshot, offset = Number(data.offset), raw = atob(String(data.payload));
      if (!state || offset !== state.offset || offset + raw.length > state.bytes.length) throw new Error("快照分片不连续");
      state.bytes.set(Uint8Array.from(raw, ch => ch.charCodeAt(0)), offset); state.offset += raw.length;
    } else if (type === "SNAPSHOT_END") {
      await this.writes;
      const state = this.snapshot;
      if (!state || state.offset !== state.bytes.length || state.seq !== BigInt(String(data.serverSeq))) throw new Error("快照不完整");
      this.doc.destroy(); this.doc = new Y.Doc(); this.observe();
      Y.applyUpdate(this.doc, state.bytes, REMOTE);
      for (const row of this.pending) Y.applyUpdate(this.doc, row.payload, REMOTE);
      this.sequence = state.seq; this.snapshot = undefined;
      this.control("APPLIED", { serverSeq: this.sequence.toString() }); this.emit();
    } else if (type === "SYNC_READY") {
      this.ready = true; this.emit(); this.flush();
    } else if (type === "UPDATE_RECEIVED") {
      const row = this.pending.find(row => row.clientSeq === data.clientSeq);
      if (row) row.receivedSeq = BigInt(String(data.serverSeq));
      if (this.sending === data.clientSeq) this.sending = null;
      this.commitArchived(); this.flush();
    } else if (type === "PROGRESS") {
      this.archived = BigInt(String(data.archivedSeq));
      // 低频 APPLIED + 服务端定期重读 head 能发现最后一条也未到达的情况。
      // head 是采样提示，不用它回退已应用进度；日志恢复由服务端 generation 栅栏关闭旧连接。
      this.commitArchived();
    }
  }
  private observe() {
    this.doc.on("update", (bytes: Uint8Array, origin: unknown) => {
      if (origin !== REMOTE) {
        const payload = bytes.slice();
        this.persisting++;
        this.writes = this.writes.then(() => this.enqueue(payload)).catch(error => this.fail(error))
          .finally(() => { this.persisting--; this.emit(); });
      }
      this.emit();
    });
  }
  private async enqueue(payload: Uint8Array, sourceIds: string[] = []) {
    if (payload.length > 1024 * 1024 || this.pending.reduce((n, row) => n + row.payload.length, 0) + payload.length > 8 * 1024 * 1024)
      throw new Error("待保存内容超过上限，请停止编辑并导出当前内容");
    const clientSeq = (this.nextClientSeq++).toString();
    const row: Pending = { id: this.owner + ":" + this.documentId + ":" + this.clientId + ":" + clientSeq,
      owner: this.owner, documentId: this.documentId, clientId: this.clientId, clientSeq, payload, sourceIds };
    await this.store.put(row); // 本地事务提交后才发送；刷新/断网不会仅留下一个内存 Promise。
    this.pending.push(row); this.emit(); this.flush();
  }
  private flush() {
    if (!this.ready || !this.socketSend || this.sending || this.disposed) return;
    const row = this.pending.find(row => row.receivedSeq === undefined);
    if (!row) return;
    this.sending = row.clientSeq; this.sentAt = Date.now();
    this.socketSend(encodeUpdate(BigInt(this.documentId), this.clientId, BigInt(row.clientSeq), row.payload));
  }
  private commitArchived() {
    const committed = this.pending.filter(row => row.receivedSeq !== undefined && row.receivedSeq <= this.archived);
    if (!committed.length) return;
    // 只在 PostgreSQL 已提交的水位覆盖此更新后清理本地待发送记录。
    this.pending = this.pending.filter(row => !committed.includes(row));
    void this.store.remove(committed.flatMap(row => [row.id, ...row.sourceIds])).catch(error => this.fail(error));
    this.emit();
  }
  private control(type: string, data: Record<string, unknown>) {
    this.socketSend?.(JSON.stringify({ v: "0.1", type, requestId: crypto.randomUUID(), data }));
  }
  private emit() { if (!this.disposed) this.onChange(this.doc.getText("content").toString(), this.pending.length + this.persisting, this.ready); }
  private fail(error: Error) { if (!this.disposed) { this.ready = false; this.onFailure(error); } }
}
