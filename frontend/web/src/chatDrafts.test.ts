import { describe, expect, it } from "vitest";
import { ChatDrafts } from "./chatDrafts";

describe("session chat drafts", () => {
  it("keeps uncertain send IDs, blocks parallel sends, and acknowledges after the view unmounts", () => {
    const drafts = new ChatDrafts();
    drafts.edit("a", "hello");
    const attempt = drafts.begin("a")!;
    expect(drafts.begin("a")).toBeNull();
    drafts.edit("a", "cannot edit during send");
    expect(drafts.get("a").text).toBe("hello");
    drafts.finish("a", attempt.pendingId, "timeout");
    const retry = drafts.begin("a")!;
    expect(retry.pendingId).toBe(attempt.pendingId);
    drafts.finish("a", retry.pendingId);
    expect(drafts.get("a").text).toBe("");
    expect(drafts.hasDrafts()).toBe(false);
  });
  it("isolates conversations and accounts, and ignores obsolete acknowledgements", () => {
    const drafts = new ChatDrafts();
    drafts.edit("a", "old");
    const old = drafts.begin("a")!;
    drafts.finish("a", old.pendingId, "offline");
    drafts.edit("a", "new");
    drafts.edit("b", "another conversation");
    const next = drafts.begin("a")!;
    expect(next.pendingId).not.toBe(old.pendingId);
    drafts.finish("a", old.pendingId);
    expect(drafts.get("a").text).toBe("new");
    expect(drafts.get("b").text).toBe("another conversation");
    expect(new ChatDrafts().get("a").text).toBe("");
  });
});
