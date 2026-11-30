import { IDBFactory } from "fake-indexeddb";
import { vi } from "vitest";

export function installHistoryBrowser() {
  vi.stubGlobal("indexedDB", new IDBFactory());
  const held = new Set<string>();
  const locks = { request: async (name: string, _options: unknown, action: (lock: object | null) => Promise<unknown>) => {
    if (held.has(name)) return action(null);
    held.add(name);
    try { return await action({ name }); } finally { held.delete(name); }
  } };
  if (typeof navigator === "undefined") vi.stubGlobal("navigator", { locks });
  else Object.defineProperty(navigator, "locks", { configurable: true, value: locks });
}
