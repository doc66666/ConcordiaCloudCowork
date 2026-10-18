export type PendingUpdate = {
  id: string; owner: string; documentId: string; clientId: string; clientSeq: string; payload: Uint8Array;
  sourceIds: string[];
  recoveryId?: string;
};
export type DocumentCheckpoint = { id: string; owner: string; documentId: string; recoveryId: string; payload: Uint8Array };
export type RecoveryDraft = { id: string; owner: string; documentId: string; recoveryId: string; text: string; payload: Uint8Array; createdAt: number };
export interface Outbox {
  load(owner: string, documentId: string): Promise<PendingUpdate[]>;
  put(update: PendingUpdate): Promise<void>;
  remove(ids: string[]): Promise<void>;
  loadCheckpoint?(owner: string, documentId: string): Promise<DocumentCheckpoint | undefined>;
  saveCheckpoint?(checkpoint: DocumentCheckpoint): Promise<void>;
  loadDrafts?(owner: string, documentId: string): Promise<RecoveryDraft[]>;
  saveDraft?(draft: RecoveryDraft): Promise<void>;
}
export class IndexedDbOutbox implements Outbox {
  private db = new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open("ccw-document-outbox", 2);
    request.onupgradeneeded = () => {
      for (const name of ["updates", "checkpoints", "drafts"])
        if (!request.result.objectStoreNames.contains(name)) request.result.createObjectStore(name, { keyPath: "id" });
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  private async transaction<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore) => IDBRequest<T>, name = "updates"): Promise<T> {
    const db = await this.db;
    return new Promise((resolve, reject) => {
      const tx = db.transaction(name, mode), request = action(tx.objectStore(name));
      tx.oncomplete = () => resolve(request.result);
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error ?? new Error("本地待发送日志保存失败"));
    });
  }
  async load(owner: string, documentId: string) {
    const rows = await this.transaction("readonly", store => store.getAll()) as PendingUpdate[];
    return rows.filter(row => row.owner === owner && row.documentId === documentId);
  }
  async put(update: PendingUpdate) { await this.transaction("readwrite", store => store.put(update)); }
  async loadCheckpoint(owner: string, documentId: string) {
    return await this.transaction("readonly", s => s.get(owner + ":" + documentId), "checkpoints") as DocumentCheckpoint | undefined;
  }
  async saveCheckpoint(checkpoint: DocumentCheckpoint) { await this.transaction("readwrite", s => s.put(checkpoint), "checkpoints"); }
  async loadDrafts(owner: string, documentId: string) {
    const rows = await this.transaction("readonly", s => s.getAll(), "drafts") as RecoveryDraft[];
    return rows.filter(r => r.owner === owner && r.documentId === documentId).sort((a,b) => b.createdAt-a.createdAt);
  }
  async saveDraft(draft: RecoveryDraft) { await this.transaction("readwrite", s => s.put(draft), "drafts"); }
  async remove(ids: string[]) {
    const db = await this.db;
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction("updates", "readwrite"), store = tx.objectStore("updates");
      for (const id of new Set(ids)) store.delete(id);
      tx.oncomplete = () => resolve(); tx.onerror = () => reject(tx.error); tx.onabort = () => reject(tx.error);
    });
  }
}
