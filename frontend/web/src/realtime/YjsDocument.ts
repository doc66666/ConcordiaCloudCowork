import * as Y from "yjs";
import { decodeUpdate, encodeUpdate } from "./binary";
import { IndexedDbOutbox, type Outbox, type PendingUpdate, type RecoveryDraft } from "./outbox";
import { encodePosition, readMembers, resolveMembers, type PresenceMember, type OnlineParticipant } from "./presence";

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
  private snapshot?: { seq: bigint; bytes: Uint8Array; offset: number; recoveryId: string };
  private recoveryId = "0";
  private hasBaseline = false;
  private storageFailed = false;
  private switching = false;
  private connectionRevision = 0;
  private writeAllowed = true;
  private checkpointTimer?: ReturnType<typeof setTimeout>;
  private checkpoints: Promise<void> = Promise.resolve();
  onRecovery: (drafts: RecoveryDraft[], message: string) => void = () => {};
  private writes: Promise<void> = Promise.resolve();
  private disposed = false;
  private polling?: ReturnType<typeof setInterval>;
  private socketSend: ((message: string | Uint8Array) => void) | null = null;
  private connectionId = "";
  private presenceEnabled = false;
  private presenceMembers: PresenceMember[] = [];
  private presenceAvailable = false;
  private presenceCapacity = false;
  private presenceReceivedAt = 0;
  private presenceLeaseMs = 15000;
  private selection: { anchor: string | null; head: string | null } = { anchor: null, head: null };
  private selectionTimer?: ReturnType<typeof setTimeout>;
  onPresence: (members: OnlineParticipant[], available: boolean, capacityReached: boolean) => void = () => {};
  onChange: (text: string, pending: number, ready: boolean) => void = () => {};
  onFailure: (error: Error) => void = () => {};
  constructor(readonly documentId: string, readonly owner: string, private store: Outbox = new IndexedDbOutbox()) {
    this.observe();
  }
  async initialize() {
    const checkpoint = await this.store.loadCheckpoint?.(this.owner, this.documentId);
    if (this.disposed) return;
    if (checkpoint) {
      this.recoveryId = checkpoint.recoveryId;
      Y.applyUpdate(this.doc, checkpoint.payload, REMOTE); this.hasBaseline = true;
    }
    const drafts = await this.store.loadDrafts?.(this.owner, this.documentId) ?? [];
    if (drafts.length) this.onRecovery(drafts, "有此前恢复保留的草稿，可查看、复制或导出；不会自动覆盖共享正文。");
    const old = await this.store.load(this.owner, this.documentId);
    if (this.disposed) return;
    // 新标签页也能恢复上次遗留的日志。新的传输身份不改变 Yjs 内部身份，因此重复恢复仍幂等。
    for (const row of old) {
      // Keep an old epoch's raw update for recovery, never silently relabel it as current.
      if ((row.recoveryId ?? "0") !== this.recoveryId) {
        this.pending.push({ ...row }); continue;
      }
      Y.applyUpdate(this.doc, row.payload, REMOTE);
      await this.enqueue(row.payload, [row.id, ...(row.sourceIds ?? [])]);
    }
    this.emit();
  }
  attach(send: (message: string | Uint8Array) => void) {
    this.disconnect(); this.socketSend = send;
    this.polling = setInterval(() => {
      if (this.ready) this.control("APPLIED", { serverSeq: this.sequence.toString() });
      if (this.ready && this.presenceEnabled) this.control("PRESENCE_UPDATE", this.selection);
      if (this.presenceAvailable && Date.now() - this.presenceReceivedAt > this.presenceLeaseMs) {
        this.presenceAvailable = false; this.presenceMembers = []; this.emitPresence();
      }
      if (this.sending && Date.now() - this.sentAt > 10000) this.fail(new Error("更新确认超时，需要重连"));
    }, 3000);
  }
  disconnect() {
    this.connectionRevision++;
    if (this.polling) clearInterval(this.polling);
    if (this.selectionTimer) clearTimeout(this.selectionTimer);
    this.selectionTimer = undefined;
    this.presenceEnabled = false; this.presenceAvailable = false; this.presenceMembers = [];
    this.presenceCapacity = false; this.connectionId = ""; this.selection = { anchor: null, head: null };
    this.socketSend = null; this.ready = false; this.sending = null; this.archived = 0n;
    for (const row of this.pending) delete row.receivedSeq;
    this.emit();
  }
  destroy() {
    if (this.checkpointTimer) clearTimeout(this.checkpointTimer);
    void this.saveCheckpoint().catch(() => {}); // already-persisted updates remain the recovery source
    this.disposed = true; this.disconnect(); this.doc.destroy();
  }
  setWriteAllowed(allowed: boolean) { this.writeAllowed = allowed; }
  setSelection(start: number | null, end: number | null) {
    if (!this.ready || !this.presenceEnabled) return;
    const text = this.doc.getText("content");
    if (start === null || end === null) this.selection = { anchor: null, head: null };
    else {
      if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || end < 0 || start > text.length || end > text.length) return;
      this.selection = { anchor: encodePosition(text, start), head: encodePosition(text, end) };
    }
    if (!this.selectionTimer) this.selectionTimer = setTimeout(() => {
      this.selectionTimer = undefined;
      if (this.ready && this.presenceEnabled) this.control("PRESENCE_UPDATE", this.selection);
    }, 100);
  }
  replaceText(value: string) {
    if (!this.hasBaseline || !this.writeAllowed || this.switching || this.storageFailed)
      throw new Error("当前无法安全保存编辑，请保留或导出文本后重试。");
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
  applyEdits(edits: {from:number;to:number;insert:string}[]) {
    if (!this.hasBaseline || !this.writeAllowed || this.switching || this.storageFailed)
      throw new Error("当前无法安全保存编辑，请保留或导出文本后重试。");
    const text=this.doc.getText("content");
    let last=0;
    for(const edit of edits){
      if(!Number.isInteger(edit.from)||!Number.isInteger(edit.to)||edit.from<last||edit.to<edit.from||edit.to>text.length)
        throw new Error("编辑位置已变化，请重新同步。");
      last=edit.to;
    }
    this.doc.transact(()=>{for(const e of [...edits].reverse()) {if(e.to>e.from)text.delete(e.from,e.to-e.from);if(e.insert)text.insert(e.from,e.insert);}});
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
    if (type === "HELLO") {
      this.connectionId = String(data.connectionId ?? "");
      this.presenceEnabled = Array.isArray(data.features) && data.features.includes("document-presence");
    } else if (type === "PRESENCE_SNAPSHOT") {
      if (!this.ready || data.documentId !== this.documentId) return;
      this.presenceReceivedAt = Date.now();
      this.presenceLeaseMs = typeof data.leaseMs === "number" && data.leaseMs >= 300 && data.leaseMs <= 60000 ? data.leaseMs : 15000;
      this.presenceAvailable = data.available === true;
      this.presenceMembers = this.presenceAvailable ? readMembers(data.participants) : [];
      this.presenceCapacity = data.capacityReached === true;
      this.emitPresence();
    } else if (type === "SNAPSHOT_BEGIN") {
      const size = Number(data.bytes);
      if (!Number.isInteger(size) || size < 2 || size > 8 * 1024 * 1024) throw new Error("快照大小无效");
      this.ready = false;
      const recoveryId = String(data.recoveryId ?? "0");
      if (recoveryId !== "0" && !/^[0-9a-f-]{36}$/i.test(recoveryId)) throw new Error("恢复标识无效");
      this.snapshot = { seq: BigInt(String(data.serverSeq)), bytes: new Uint8Array(size), offset: 0, recoveryId };
    } else if (type === "SNAPSHOT_CHUNK") {
      const state = this.snapshot, offset = Number(data.offset), raw = atob(String(data.payload));
      if (!state || offset !== state.offset || offset + raw.length > state.bytes.length) throw new Error("快照分片不连续");
      state.bytes.set(Uint8Array.from(raw, ch => ch.charCodeAt(0)), offset); state.offset += raw.length;
    } else if (type === "SNAPSHOT_END") {
      const revision = this.connectionRevision;
      const stale = () => this.disposed || revision !== this.connectionRevision;
      this.switching = true;
      try {
      await this.writes;
      if (stale()) return;
      const state = this.snapshot;
      if (!state || state.offset !== state.bytes.length || state.seq !== BigInt(String(data.serverSeq))) throw new Error("快照不完整");
      const changed = state.recoveryId !== this.recoveryId || this.pending.some(row => (row.recoveryId ?? "0") !== state.recoveryId);
      if (changed) {
        if (this.checkpointTimer) clearTimeout(this.checkpointTimer);
        await this.checkpoints;
        if (stale()) return;
        const draft: RecoveryDraft = { id: crypto.randomUUID(), owner: this.owner, documentId: this.documentId,
          recoveryId: this.recoveryId, text: this.doc.getText("content").toString(), payload: Y.encodeStateAsUpdate(this.doc), createdAt: Date.now() };
        // Backup first. On quota failure, abort switching and retain all original outbox rows.
        if (this.hasBaseline || this.pending.length) {
          if (!this.store.saveDraft) throw new Error("本地草稿备份不可用，已停止恢复切换，请导出当前内容。");
          await this.store.saveDraft(draft);
          if (stale()) return;
          // Retain incompatible raw updates too; they may reference data absent from the visible text.
          for (const row of this.pending) await this.store.saveDraft({ ...draft, id: draft.id + ":" + row.id, payload: row.payload, text: "" });
          if (stale()) return;
          await this.store.remove(this.pending.flatMap(row => [row.id, ...(row.sourceIds ?? [])]));
          if (stale()) return;
        }
        this.pending = []; this.sending = null;
        const saved = await this.store.loadDrafts?.(this.owner, this.documentId) ?? [];
        if (stale()) return;
        this.onRecovery(saved,
          "文档已从可靠版本恢复，部分修改可能缺失。旧草稿已隔离，请检查正文；不会自动重放或覆盖他人修改。");
      }
      this.recoveryId = state.recoveryId;
      this.doc.destroy(); this.doc = new Y.Doc(); this.observe();
      Y.applyUpdate(this.doc, state.bytes, REMOTE);
      for (const row of this.pending) Y.applyUpdate(this.doc, row.payload, REMOTE);
      this.sequence = state.seq; this.snapshot = undefined;
      this.hasBaseline = true;
      await this.saveCheckpoint();
      if (stale()) return;
      this.control("APPLIED", { serverSeq: this.sequence.toString() }); this.emit();
      } finally { this.switching = false; }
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
        this.writes = this.writes.then(() => this.enqueue(payload)).catch(() => {
          this.storageFailed = true; this.fail(new Error("本地保存失败，编辑已暂停。请勿关闭页面，先导出当前文本并检查浏览器存储空间。"));
        })
          .finally(() => { this.persisting--; this.emit(); });
      }
      if (this.hasBaseline && !this.switching && !this.disposed) {
        if (this.checkpointTimer) clearTimeout(this.checkpointTimer);
        this.checkpointTimer = setTimeout(() => { void this.saveCheckpoint().catch(error => { this.storageFailed=true;this.fail(error); }); }, 500);
      }
      this.emit();
    });
  }
  private async enqueue(payload: Uint8Array, sourceIds: string[] = []) {
    if (payload.length > 1024 * 1024 || this.pending.reduce((n, row) => n + row.payload.length, 0) + payload.length > 8 * 1024 * 1024)
      throw new Error("待保存内容超过上限，请停止编辑并导出当前内容");
    const clientSeq = (this.nextClientSeq++).toString();
    const row: Pending = { id: this.owner + ":" + this.documentId + ":" + this.clientId + ":" + clientSeq,
      owner: this.owner, documentId: this.documentId, clientId: this.clientId, clientSeq, payload, sourceIds, recoveryId: this.recoveryId };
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
  private saveCheckpoint() {
    if (this.disposed || !this.hasBaseline || !this.store.saveCheckpoint) return Promise.resolve();
    const checkpoint = { id: this.owner + ":" + this.documentId, owner: this.owner, documentId: this.documentId,
      recoveryId: this.recoveryId, payload: Y.encodeStateAsUpdate(this.doc) };
    this.checkpoints = this.checkpoints.then(() => this.store.saveCheckpoint!(checkpoint));
    return this.checkpoints;
  }
  private emitPresence() {
    if (!this.disposed) this.onPresence(resolveMembers(this.presenceMembers, this.doc, this.connectionId), this.presenceAvailable, this.presenceCapacity);
  }
  private emit() {
    if (!this.disposed) {
      this.onChange(this.doc.getText("content").toString(), this.pending.length + this.persisting, this.ready);
      this.emitPresence();
    }
  }
  private fail(error: Error) { if (!this.disposed) { this.ready = false; this.onFailure(error); } }
}
