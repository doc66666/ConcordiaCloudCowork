import type ExcelJS from "exceljs";
import type { JSONContent } from "@tiptap/react";
import { exportDocx, exportWorkbook } from "./formats";
export type DraftContent = { kind: "text"; text: string; bom: boolean; crlf: boolean }
  | { kind: "sheet"; model: ExcelJS.WorkbookModel; csv: boolean }
  | { kind: "word"; json: JSONContent } | { kind: "blob"; blob: Blob };
export interface FileDraft {
  id: string; revision: string; ownerId: string; workspaceId: number; nodeId: number;
  name: string; rowVersion: number; updatedAt: number; source: "human" | "agent";
  content: DraftContent; copy?: boolean; copyTarget?: string; uncertain?: boolean; saveHash?: string; volatile?: boolean;
}
const notice = () => { if (typeof window !== "undefined") window.dispatchEvent(new Event("concordia:drafts-changed")); };
const req = <T>(r: IDBRequest<T>) => new Promise<T>((resolve, reject) => {
  r.onsuccess = () => resolve(r.result); r.onerror = () => reject(r.error);
});
export class FileDraftStore {
  private memory = new Map<string, FileDraft>();
  private journal: Promise<unknown> = Promise.resolve();
  constructor(private name = "concordia-file-drafts-v1") {}
  private async tx<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore) => Promise<T>): Promise<T> {
    if (typeof indexedDB === "undefined") throw new Error("浏览器本地草稿存储不可用，请下载备份。");
    const opening = indexedDB.open(this.name, 1);
    opening.onupgradeneeded = () => opening.result.createObjectStore("drafts", { keyPath: "id" }).createIndex("owner", "ownerId");
    const db = await req(opening);
    try {
      const tx = db.transaction("drafts", mode), done = new Promise<void>((resolve, reject) => {
        tx.oncomplete = () => resolve(); tx.onabort = tx.onerror = () => reject(tx.error ?? new Error("本地草稿保存失败，请下载备份。"));
      });
      const work = action(tx.objectStore("drafts")).catch(e => { try { tx.abort(); } catch {} throw e; });
      return (await Promise.all([work, done]))[0];
    } finally { db.close(); }
  }
  async list(ownerId: string): Promise<FileDraft[]> {
    const rows = await this.tx("readonly", s => req<FileDraft[]>(s.index("owner").getAll(ownerId))).catch(error => {
      if ([...this.memory.values()].some(d => d.ownerId === ownerId)) return [];
      throw error;
    });
    const all = new Map(rows.map(d => [d.id, d]));
    for (const d of this.memory.values()) if (d.ownerId === ownerId) all.set(d.id, d);
    return [...all.values()].sort((a, b) => b.updatedAt - a.updatedAt);
  }
  save(draft: FileDraft): Promise<void> {
    const copy = structuredClone(draft); delete copy.volatile;
    this.memory.set(copy.id, { ...copy, volatile: true });
    // Latest edit supersedes queued writes. Never generate an Office ZIP on each keystroke.
    const work = this.journal.catch(() => {}).then(async () => {
      if (this.memory.get(copy.id)?.revision !== copy.revision) return;
      await this.tx("readwrite", async s => {
        const all = await req<FileDraft[]>(s.index("owner").getAll(copy.ownerId));
        const bytes = (d: FileDraft) => d.content.kind === "blob" ? d.content.blob.size : new TextEncoder().encode(JSON.stringify(d.content)).byteLength;
        const others = all.filter(d => d.id !== copy.id);
        if (bytes(copy) > 20 * 1024 * 1024 || others.length >= 32 || others.reduce((n, d) => n + bytes(d), bytes(copy)) > 64 * 1024 * 1024)
          throw new Error("本地草稿空间已满，请下载并清理旧草稿。本次修改尚未落盘。");
        await req(s.put(copy));
      });
      if (this.memory.get(copy.id)?.revision === copy.revision) this.memory.set(copy.id, copy);
    }).finally(notice); this.journal = work; return work;
  }
  remove(id: string, revision: string): Promise<void> {
    const work = this.journal.catch(() => {}).then(async () => {
      await this.tx("readwrite", async s => {
        const current = await req<FileDraft | undefined>(s.get(id));
        if (current?.revision === revision) await req(s.delete(id));
      });
      if (this.memory.get(id)?.revision === revision) this.memory.delete(id);
      notice();
    }); this.journal = work; return work;
  }
}
export const fileDrafts = new FileDraftStore();
export async function draftBlob(content: DraftContent): Promise<Blob> {
  if (content.kind === "blob") return content.blob;
  if (content.kind === "word") return exportDocx(content.json);
  if (content.kind === "sheet") {
    const { default: Excel } = await import("exceljs"); const book = new Excel.Workbook(); book.model = content.model;
    return exportWorkbook(book, content.csv);
  }
  return new Blob([(content.bom ? "\ufeff" : "") + (content.crlf ? content.text.replace(/\r?\n/g, "\r\n") : content.text)], { type: "text/plain;charset=utf-8" });
}
export async function downloadDraft(draft: FileDraft) {
  const url = URL.createObjectURL(await draftBlob(draft.content));
  const link = document.createElement("a"); link.href = url; link.download = draft.name; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
