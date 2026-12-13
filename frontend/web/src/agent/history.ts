import { isAIMessage, isHumanMessage, isToolMessage, type BaseMessage } from "@langchain/core/messages";
import { AgentImageError, inspectImage, MAX_STORED_IMAGE_BYTES, MAX_STORED_IMAGES } from "./images";

export interface HistoryImage {
  id: string; name: string; mimeType: string; bytes: number; width: number; height: number; sha256: string;
  sourceSessionId: string; sourceTurnId: string;
}
interface StoredImage {
  id: string; ownerId: number; blob: Blob; bytes: number; sha256: string; sessionIds: string[];
}

export interface HistoryMessage {
  id: string;
  role: "user" | "assistant" | "tool";
  content: string;
  createdAt: number;
  toolCalls?: { id: string; name: string; args: Record<string, unknown> }[];
  toolCallId?: string;
  name?: string;
  images?: HistoryImage[];
}
export interface HistoryTurn {
  id: string; sessionId: string; ownerId: number; createdAt: number;
  status: "running" | "completed" | "cancelled" | "failed" | "interrupted";
  messages: HistoryMessage[];
  partialAnswer?: string;
}
// Visible provider text belongs to the local UI only. SessionMemory and
// cross-session snapshots exclusively consume turns(), which strips this field.
export interface DisplayTurn extends HistoryTurn { displayThinking?: string }
export interface HistoryReference {
  id: string; sourceSessionId: string; sourceTitle: string; sourceWorkspaceId: number | null;
  sourceTurnId: string; sourceTurnStatus: HistoryTurn["status"];
  message: HistoryMessage; reason: string; selectedAt: number;
  mode: "original" | "summary" | "dropped"; summary?: string;
  // Immutable selected-turn snapshot. Kept locally, never injected wholesale into model requests.
  turnSnapshot?: HistoryTurn;
}
export interface AgentSession {
  id: string; ownerId: number; workspaceId: number | null; title: string;
  createdAt: number; updatedAt: number; allowedSessionIds: string[];
  references: HistoryReference[]; summary: string; summarizedThrough: string | null;
  historyCursors?: Record<string, string | null>;
}

export class HistoryError extends Error {}
const storageFailure = () => new HistoryError("会话历史未能保存。请检查浏览器存储空间或隐私设置；为避免丢失记录，任务已停止。");

function request<T>(req: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => { req.onsuccess = () => resolve(req.result); req.onerror = () => reject(storageFailure()); });
}

// Original images live in a separate Blob store; no base64, credentials or live leases in chat records.
export class AgentHistoryStore {
  constructor(private readonly databaseName = "concordia-agent-history-v1") {}

  private open(): Promise<IDBDatabase> {
    return new Promise((resolve, reject) => {
      if (typeof indexedDB === "undefined") { reject(storageFailure()); return; }
      const req = indexedDB.open(this.databaseName, 2);
      req.onupgradeneeded = () => {
        if (!req.result.objectStoreNames.contains("sessions")) req.result.createObjectStore("sessions", { keyPath: "id" }).createIndex("ownerId", "ownerId");
        if (!req.result.objectStoreNames.contains("turns")) req.result.createObjectStore("turns", { keyPath: "id" }).createIndex("sessionId", "sessionId");
        if (!req.result.objectStoreNames.contains("images")) req.result.createObjectStore("images", { keyPath: "id" }).createIndex("ownerId", "ownerId");
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(storageFailure());
      req.onblocked = () => reject(storageFailure());
    });
  }

  private async transaction<T>(names: string[], mode: IDBTransactionMode, action: (tx: IDBTransaction) => Promise<T>): Promise<T> {
    const db = await this.open();
    try {
      const tx = db.transaction(names, mode);
      const done = new Promise<void>((resolve, reject) => {
        tx.oncomplete = () => resolve(); tx.onerror = tx.onabort = () => reject(storageFailure());
      });
      // Attach handlers before the transaction can fail; do not leave a rejected promise behind.
      const work = action(tx).catch(error => { try { tx.abort(); } catch { /* already finished */ } throw error; });
      return (await Promise.all([work, done]))[0];
    } finally { db.close(); }
  }

  private async owned(tx: IDBTransaction, ownerId: number, id: string): Promise<AgentSession> {
    const session = await request<AgentSession | undefined>(tx.objectStore("sessions").get(id));
    if (!session || session.ownerId !== ownerId) throw new HistoryError("会话不存在或不属于当前用户。");
    return session;
  }

  list(ownerId: number): Promise<AgentSession[]> {
    return this.transaction(["sessions"], "readonly", async tx =>
      (await request<AgentSession[]>(tx.objectStore("sessions").index("ownerId").getAll(ownerId)))
        .sort((a, b) => b.updatedAt - a.updatedAt || a.id.localeCompare(b.id)));
  }
  get(ownerId: number, id: string) {
    return this.transaction(["sessions"], "readonly", tx => this.owned(tx, ownerId, id));
  }
  async create(ownerId: number, workspaceId: number | null, title = "新会话"): Promise<AgentSession> {
    const now = Date.now();
    const session: AgentSession = { id: crypto.randomUUID(), ownerId, workspaceId, title: title.slice(0, 80),
      createdAt: now, updatedAt: now, allowedSessionIds: [], references: [], summary: "", summarizedThrough: null };
    await this.transaction(["sessions"], "readwrite", async tx => { await request(tx.objectStore("sessions").add(session)); });
    return session;
  }
  update(ownerId: number, id: string, patch: Partial<Pick<AgentSession, "title" | "allowedSessionIds" | "references" | "summary" | "summarizedThrough" | "historyCursors">>) {
    return this.transaction(["sessions", "turns", "images"], "readwrite", async tx => {
      const session = { ...await this.owned(tx, ownerId, id), ...patch, updatedAt: Date.now() };
      if (patch.references) await this.syncImages(tx, ownerId, session);
      await request(tx.objectStore("sessions").put(session)); return session;
    });
  }
  conversation(ownerId: number, id: string): Promise<DisplayTurn[]> {
    return this.transaction(["sessions", "turns"], "readonly", async tx => {
      await this.owned(tx, ownerId, id);
      return (await request<DisplayTurn[]>(tx.objectStore("turns").index("sessionId").getAll(id)))
        .filter(t => t.ownerId === ownerId).sort((a, b) => a.createdAt - b.createdAt || a.id.localeCompare(b.id));
    });
  }
  async turns(ownerId: number, id: string): Promise<HistoryTurn[]> {
    return (await this.conversation(ownerId, id)).map(({ displayThinking: _display, ...turn }) => turn);
  }
  putTurn(ownerId: number, turn: DisplayTurn) {
    return this.transaction(["sessions", "turns"], "readwrite", async tx => {
      const session = await this.owned(tx, ownerId, turn.sessionId);
      if (turn.ownerId !== ownerId) throw new HistoryError("会话身份不匹配。");
      await request(tx.objectStore("turns").put(turn));
      await request(tx.objectStore("sessions").put({ ...session, updatedAt: Date.now() }));
    });
  }
  remove(ownerId: number, id: string) {
    return this.transaction(["sessions", "turns", "images"], "readwrite", async tx => {
      await this.owned(tx, ownerId, id);
      const keys = await request(tx.objectStore("turns").index("sessionId").getAllKeys(id));
      for (const key of keys) tx.objectStore("turns").delete(key);
      await request(tx.objectStore("sessions").delete(id));
      const images = await request<StoredImage[]>(tx.objectStore("images").index("ownerId").getAll(ownerId));
      for (const image of images.filter(i => i.sessionIds.includes(id))) {
        image.sessionIds = image.sessionIds.filter(s => s !== id);
        if (image.sessionIds.length) await request(tx.objectStore("images").put(image));
        else await request(tx.objectStore("images").delete(image.id));
      }
      // Other sessions' selected snapshots pin their original image Blobs too.
    });
  }

  private async syncImages(tx: IDBTransaction, ownerId: number, session: AgentSession) {
    const turns = await request<HistoryTurn[]>(tx.objectStore("turns").index("sessionId").getAll(session.id));
    const wanted = new Set([
      ...turns.filter(t => t.ownerId === ownerId).flatMap(t => t.messages.flatMap(m => m.images ?? [])).filter(i => i.sourceSessionId === session.id),
      ...session.references.flatMap(r => (r.turnSnapshot?.messages ?? [r.message]).flatMap(m => m.images ?? [])),
    ].map(i => i.id));
    const images = await request<StoredImage[]>(tx.objectStore("images").index("ownerId").getAll(ownerId));
    if ([...wanted].some(id => !images.some(i => i.id === id))) throw new HistoryError("引用图片已不存在，未保存不完整的引用。请重新读取来源。");
    for (const image of images) {
      const pinned = image.sessionIds.includes(session.id), needed = wanted.has(image.id);
      if (pinned === needed) continue;
      image.sessionIds = needed ? [...image.sessionIds, session.id] : image.sessionIds.filter(id => id !== session.id);
      if (image.sessionIds.length) await request(tx.objectStore("images").put(image));
      else await request(tx.objectStore("images").delete(image.id));
    }
  }

  async saveImage(ownerId: number, sessionId: string, turnId: string, blob: Blob, name: string): Promise<HistoryImage> {
    const inspected = await inspectImage(blob);
    return this.transaction(["sessions", "images"], "readwrite", async tx => {
      await this.owned(tx, ownerId, sessionId);
      const all = await request<StoredImage[]>(tx.objectStore("images").index("ownerId").getAll(ownerId));
      let row = all.find(i => i.sha256 === inspected.sha256);
      if (!row) {
        if (all.length >= MAX_STORED_IMAGES || all.reduce((sum, i) => sum + i.bytes, 0) + inspected.bytes > MAX_STORED_IMAGE_BYTES)
          throw new AgentImageError("IMAGE_HISTORY_FULL", "本机图片历史已达64MiB或256张上限，请删除不用的会话/引用后重试；未静默丢弃原图。");
        row = { id: crypto.randomUUID(), ownerId, blob: inspected.blob, bytes: inspected.bytes, sha256: inspected.sha256, sessionIds: [] };
      }
      if (!row.sessionIds.includes(sessionId)) row.sessionIds.push(sessionId);
      await request(tx.objectStore("images").put(row));
      const { blob: _blob, ...metadata } = inspected;
      return { ...metadata, id: row.id, name: name.slice(0, 255), sourceSessionId: sessionId, sourceTurnId: turnId };
    });
  }

  readImage(ownerId: number, sessionId: string, imageId: string) {
    return this.transaction(["sessions", "turns", "images"], "readonly", async tx => {
      const session = await this.owned(tx, ownerId, sessionId);
      const turns = await request<HistoryTurn[]>(tx.objectStore("turns").index("sessionId").getAll(sessionId));
      const allowed = [
        ...turns.filter(t => t.ownerId === ownerId).flatMap(t => t.messages.flatMap(m => m.images ?? [])).filter(i => i.sourceSessionId === sessionId),
        ...session.references.filter(r => session.allowedSessionIds.includes(r.sourceSessionId))
          .flatMap(r => (r.turnSnapshot?.messages ?? [r.message]).flatMap(m => m.images ?? [])),
      ];
      if (!allowed.some(i => i.id === imageId)) throw new HistoryError("图片不存在或来源未授权，请先选择来源并引入该轮记录。");
      const image = await request<StoredImage | undefined>(tx.objectStore("images").get(imageId));
      if (!image || image.ownerId !== ownerId || !image.sessionIds.includes(sessionId)) throw new HistoryError("原图未保存或已被清理，不能通过占位信息恢复。");
      return image.blob;
    });
  }
}
export const agentHistory = new AgentHistoryStore();

export function messageText(message: BaseMessage): string {
  return typeof message.content === "string" ? message.content : message.content
    .filter(p => p.type === "text").map(p => "text" in p ? String(p.text) : "").join("");
}
export function historyMessage(message: BaseMessage): HistoryMessage {
  const content = messageText(message);
  return { id: crypto.randomUUID(), createdAt: Date.now(), role: isHumanMessage(message) ? "user" : isToolMessage(message) ? "tool" : "assistant", content,
    ...(isAIMessage(message) && message.tool_calls?.length ? { toolCalls: message.tool_calls.map(c => ({ id: c.id!, name: c.name, args: c.args })) } : {}),
    ...(isToolMessage(message) ? { toolCallId: message.tool_call_id, name: message.name } : {}) };
}

export function originalText(message: HistoryMessage): string {
  return message.toolCalls?.length ? JSON.stringify({ content: message.content, toolCalls: message.toolCalls }) : message.content;
}

// A browser tab crash releases Web Locks. The next task marks unfinished turns interrupted,
// never resumes business tools. Other sessions can still run in other tabs.
export async function withAgentSessionLock<T>(ownerId: number, sessionId: string, action: () => Promise<T>): Promise<T> {
  if (typeof navigator === "undefined" || !navigator.locks)
    throw new HistoryError("当前浏览器不支持会话互斥锁，请使用新版浏览器并通过 HTTPS 或 localhost 打开。");
  return navigator.locks.request(`concordia:agent:${ownerId}:${sessionId}`, { ifAvailable: true }, lock => {
    if (!lock) throw new HistoryError("这个会话正在另一个页面执行，请等待结束或使用新会话。");
    return action();
  });
}
