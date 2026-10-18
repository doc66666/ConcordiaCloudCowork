import * as Y from "yjs";

export type PresenceMember = {
  connectionId: string; userId: string; clientInstanceId: string;
  anchor: string | null; head: string | null;
};
export type OnlineParticipant = {
  connectionId: string; userId: string; self: boolean; color: string;
  start: number | null; end: number | null;
};
const uuid = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
const colors = ["#2563eb", "#a21caf", "#047857", "#b45309", "#be123c", "#4338ca"];

export function encodePosition(text: Y.Text, index: number) {
  return btoa(String.fromCharCode(...Y.encodeRelativePosition(Y.createRelativePositionFromTypeIndex(text, index))));
}
export function readMembers(value: unknown): PresenceMember[] {
  if (!Array.isArray(value) || value.length > 32) return [];
  const seen = new Set<string>();
  return value.filter((row): row is PresenceMember => {
    if (!row || typeof row.connectionId !== "string" || !uuid.test(row.connectionId)
      || typeof row.userId !== "string" || !/^[1-9][0-9]{0,18}$/.test(row.userId)
      || typeof row.clientInstanceId !== "string" || !uuid.test(row.clientInstanceId) || seen.has(row.connectionId)) return false;
    seen.add(row.connectionId); return true;
  }).map(row => ({ ...row,
    anchor: typeof row.anchor === "string" && row.anchor.length <= 256 ? row.anchor : null,
    head: typeof row.head === "string" && row.head.length <= 256 ? row.head : null,
  }));
}
export function resolveMembers(members: PresenceMember[], doc: Y.Doc, self: string): OnlineParticipant[] {
  const text = doc.getText("content");
  function position(encoded: string | null) {
    if (!encoded) return null;
    try {
      const relative = Y.decodeRelativePosition(Uint8Array.from(atob(encoded), ch => ch.charCodeAt(0)));
      const absolute = Y.createAbsolutePositionFromRelativePosition(relative, doc);
      return absolute?.type === text && absolute.index >= 0 && absolute.index <= text.length ? absolute.index : null;
    } catch { return null; } // 其他用户的无效光标不能中断正文处理。
  }
  return members.map(member => {
    let hash = 0;
    for (const character of member.userId) hash = (hash * 31 + character.charCodeAt(0)) >>> 0;
    const anchor = position(member.anchor), head = position(member.head);
    return { connectionId: member.connectionId, userId: member.userId, self: member.connectionId === self,
      color: colors[hash % colors.length],
      start: anchor !== null && head !== null ? Math.min(anchor, head) : null,
      end: anchor !== null && head !== null ? Math.max(anchor, head) : null };
  });
}
