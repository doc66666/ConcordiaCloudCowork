export type PendingUpdate = {
  id: string; owner: string; documentId: string; clientId: string; clientSeq: string; payload: Uint8Array;
  sourceIds: string[];
};
export interface Outbox {
  load(owner: string, documentId: string): Promise<PendingUpdate[]>;
  put(update: PendingUpdate): Promise<void>;
  remove(ids: string[]): Promise<void>;
}
export class IndexedDbOutbox implements Outbox {
  private db = new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open("ccw-document-outbox", 1);
    request.onupgradeneeded = () => request.result.createObjectStore("updates", { keyPath: "id" });
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  private async transaction<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore) => IDBRequest<T>): Promise<T> {
    const db = await this.db;
    return new Promise((resolve, reject) => {
      const tx = db.transaction("updates", mode), request = action(tx.objectStore("updates"));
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
  async remove(ids: string[]) {
    const db = await this.db;
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction("updates", "readwrite"), store = tx.objectStore("updates");
      for (const id of new Set(ids)) store.delete(id);
      tx.oncomplete = () => resolve(); tx.onerror = () => reject(tx.error); tx.onabort = () => reject(tx.error);
    });
  }
}
