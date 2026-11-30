import { isAIMessage, isHumanMessage, isToolMessage, type BaseMessage } from "@langchain/core/messages";

export interface HistoryMessage {
  id: string;
  role: "user" | "assistant" | "tool";
  content: string;
  createdAt: number;
  toolCalls?: { id: string; name: string; args: Record<string, unknown> }[];
  toolCallId?: string;
  name?: string;
}
export interface HistoryTurn {
  id: string; sessionId: string; ownerId: number; createdAt: number;
  status: "running" | "completed" | "cancelled" | "failed" | "interrupted";
  messages: HistoryMessage[];
  partialAnswer?: string;
}
export interface HistoryReference {
  id: string; sourceSessionId: string; sourceTitle: string; sourceWorkspaceId: number | null;
  sourceTurnId: string; sourceTurnStatus: HistoryTurn["status"];
  message: HistoryMessage; reason: string; selectedAt: number;
  mode: "original" | "summary" | "dropped"; summary?: string;
}
export interface AgentSession {
  id: string; ownerId: number; workspaceId: number | null; title: string;
  createdAt: number; updatedAt: number; allowedSessionIds: string[];
  references: HistoryReference[]; summary: string; summarizedThrough: string | null;
}

export class HistoryError extends Error {}
const storageFailure = () => new HistoryError("会话历史未能保存。请检查浏览器存储空间或隐私设置；为避免丢失记录，任务已停止。");

function request<T>(req: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => { req.onsuccess = () => resolve(req.result); req.onerror = () => reject(storageFailure()); });
}

// Native IndexedDB only. No credentials, SDK objects, file Blobs or live leases belong here.
export class AgentHistoryStore {
  constructor(private readonly databaseName = "concordia-agent-history-v1") {}

  private open(): Promise<IDBDatabase> {
    return new Promise((resolve, reject) => {
      if (typeof indexedDB === "undefined") { reject(storageFailure()); return; }
      const req = indexedDB.open(this.databaseName, 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("sessions", { keyPath: "id" }).createIndex("ownerId", "ownerId");
        req.result.createObjectStore("turns", { keyPath: "id" }).createIndex("sessionId", "sessionId");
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
  update(ownerId: number, id: string, patch: Partial<Pick<AgentSession, "title" | "allowedSessionIds" | "references" | "summary" | "summarizedThrough">>) {
    return this.transaction(["sessions"], "readwrite", async tx => {
      const session = { ...await this.owned(tx, ownerId, id), ...patch, updatedAt: Date.now() };
      await request(tx.objectStore("sessions").put(session)); return session;
    });
  }
  turns(ownerId: number, id: string): Promise<HistoryTurn[]> {
    return this.transaction(["sessions", "turns"], "readonly", async tx => {
      await this.owned(tx, ownerId, id);
      return (await request<HistoryTurn[]>(tx.objectStore("turns").index("sessionId").getAll(id)))
        .filter(t => t.ownerId === ownerId).sort((a, b) => a.createdAt - b.createdAt || a.id.localeCompare(b.id));
    });
  }
  putTurn(ownerId: number, turn: HistoryTurn) {
    return this.transaction(["sessions", "turns"], "readwrite", async tx => {
      const session = await this.owned(tx, ownerId, turn.sessionId);
      if (turn.ownerId !== ownerId) throw new HistoryError("会话身份不匹配。");
      await request(tx.objectStore("turns").put(turn));
      await request(tx.objectStore("sessions").put({ ...session, updatedAt: Date.now() }));
    });
  }
  remove(ownerId: number, id: string) {
    return this.transaction(["sessions", "turns"], "readwrite", async tx => {
      await this.owned(tx, ownerId, id);
      const keys = await request(tx.objectStore("turns").index("sessionId").getAllKeys(id));
      for (const key of keys) tx.objectStore("turns").delete(key);
      await request(tx.objectStore("sessions").delete(id));
      // References in other sessions deliberately retain their immutable original snapshots.
    });
  }
}
export const agentHistory = new AgentHistoryStore();

export function historyMessage(message: BaseMessage): HistoryMessage {
  const content = typeof message.content === "string" ? message.content : message.content
    .filter(p => p.type === "text").map(p => "text" in p ? String(p.text) : "").join("");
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
