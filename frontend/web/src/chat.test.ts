import { describe, it, expect } from "vitest";
import { invitationActionPath, invitationCard, mergeMessages, type ChatMessage } from "./chat";

describe("chat message contract", () => {
  const id = "e5cc7104-6467-4f19-9ac6-a7b10bbf12e0";
  it("only maps fixed actions and never uses a URL or function from a card", () => {
    expect(invitationActionPath(id, "ACCEPT_INVITATION")).toBe(`/invitations/${id}/accept`);
    expect(invitationActionPath(id, "DECLINE_INVITATION")).toBe(`/invitations/${id}/decline`);
    expect(invitationActionPath(id, "https://attacker.example")).toBeNull();
    expect(invitationActionPath("../../auth/logout", "ACCEPT_INVITATION")).toBeNull();
    expect(invitationCard({ type:"card", schemaVersion:2, kind:"workspace_invitation" })).toBeNull();
    expect(invitationCard({ type:"card", schemaVersion:1, kind:"other" })).toBeNull();
  });
  it("deduplicates and sorts sequences without JS number precision loss", () => {
    const m = (seq: string) => ({ seq } as ChatMessage);
    expect(mergeMessages([m("9007199254740993")], [m("9007199254740992"),m("9007199254740993")]).map(m => m.seq))
      .toEqual(["9007199254740992", "9007199254740993"]);
  });
});
