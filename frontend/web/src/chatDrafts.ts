import type { ChatConversation } from "./chat";

type Draft = {
  text: string;
  pendingId: string | null;
  sending: boolean;
  error: string;
};
const empty: Draft = { text: "", pendingId: null, sending: false, error: "" };

// One store per signed-in session, never shared between accounts or persisted in localStorage.
export class ChatDrafts {
  private drafts = new Map<string, Draft>();
  private listeners = new Set<() => void>();
  selected: ChatConversation | null = null;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };
  get = (id: string) => this.drafts.get(id) ?? empty;
  hasDrafts = () =>
    [...this.drafts.values()].some((draft) => Boolean(draft.text));
  private put(id: string, draft: Draft) {
    this.drafts.set(id, draft);
    this.listeners.forEach((listener) => listener());
  }
  edit(id: string, text: string) {
    const old = this.get(id);
    if (old.sending || old.text === text) return;
    this.put(id, { text, pendingId: null, sending: false, error: "" });
  }
  begin(id: string) {
    const old = this.get(id);
    if (old.sending || !old.text.trim()) return null;
    const draft = {
      ...old,
      pendingId: old.pendingId ?? crypto.randomUUID(),
      sending: true,
      error: "",
    };
    this.put(id, draft);
    return draft;
  }
  finish(id: string, pendingId: string, error = "") {
    const old = this.get(id);
    if (old.pendingId !== pendingId) return;
    this.put(id, error ? { ...old, sending: false, error } : empty);
  }
}
