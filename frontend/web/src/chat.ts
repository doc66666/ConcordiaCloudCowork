export interface ChatConversation {
  id: string;
  kind: "DIRECT" | "WORKSPACE";
  peerId: string | null;
  workspaceId: string | null;
  lastSeq: string;
}
export interface ChatMessage {
  conversationId: string;
  seq: string;
  senderId: string;
  clientMessageId: string;
  body: Record<string, unknown>;
  createdAt: string;
}
export interface InvitationCardData {
  invitationId: string;
  workspaceName: string;
  recipientId: string;
}
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export function invitationCard(body: Record<string, unknown>): InvitationCardData | null {
  if (body.type !== "card" || body.schemaVersion !== 1 || body.kind !== "workspace_invitation") return null;
  const data = body.data as Partial<InvitationCardData> | undefined;
  if (!data || typeof data.invitationId !== "string" || !uuid.test(data.invitationId)
      || typeof data.workspaceName !== "string" || typeof data.recipientId !== "string") return null;
  return data as InvitationCardData;
}
// Messages contain data, never executable code, HTTP methods, or arbitrary URLs.
export function invitationActionPath(id: string, action: string): string | null {
  if (!uuid.test(id)) return null;
  if (action === "ACCEPT_INVITATION") return `/invitations/${id}/accept`;
  if (action === "DECLINE_INVITATION") return `/invitations/${id}/decline`;
  return null;
}
export function mergeMessages(current: ChatMessage[], incoming: ChatMessage[]): ChatMessage[] {
  const entries = new Map(current.map(item => [item.seq, item]));
  incoming.forEach(item => entries.set(item.seq, item));
  return [...entries.values()].sort((a,b) => BigInt(a.seq) < BigInt(b.seq) ? -1 : BigInt(a.seq) > BigInt(b.seq) ? 1 : 0).slice(-500);
}
