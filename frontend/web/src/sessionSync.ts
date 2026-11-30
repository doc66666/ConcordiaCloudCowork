// Coordination metadata only: never persist bearer/refresh tokens or document content.
export interface SessionStamp { epoch: string; userId: string | null; sessionId?: string }
export interface SessionCoordination {
  read(): SessionStamp | null;
  write(stamp: SessionStamp): void;
  subscribe(listener: () => void): () => void;
}
const key = "concordia:login-state:v1";
export function browserSessionCoordination(): SessionCoordination | undefined {
  if (typeof window === "undefined") return;
  const listeners = new Set<() => void>();
  const notify = () => listeners.forEach(listener => listener());
  const channel = typeof window.BroadcastChannel === "function" ? new window.BroadcastChannel(key) : null;
  channel?.addEventListener("message", notify);
  window.addEventListener("storage", event => { if (event.key === key) notify(); });
  window.addEventListener("focus", notify);
  document.addEventListener("visibilitychange", () => { if (!document.hidden) notify(); });
  return {
    read() {
      try {
        const value = JSON.parse(localStorage.getItem(key) ?? "null");
        return value && typeof value.epoch === "string" && (value.userId === null || typeof value.userId === "string") ? value : null;
      } catch { return null; }
    },
    write(stamp) {
      // Server-side expected sid still protects writes when browser storage is unavailable.
      try { localStorage.setItem(key, JSON.stringify(stamp)); } catch { /* no credentials stored */ }
      channel?.postMessage(stamp);
      notify();
    },
    subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener); },
  };
}
