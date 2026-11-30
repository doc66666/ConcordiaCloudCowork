// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import ChatPanel from "./ChatPanel";
import { api, ApiError } from "./api";
import { ChatDrafts } from "./chatDrafts";
vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  api: { request: vi.fn(), currentUserId: () => "1" },
}));
const request = vi.mocked(api.request);
const chat = {
  id: "chat-1",
  kind: "DIRECT",
  peerId: "2",
  peer: { id: "2", displayName: "小林", email: "lin@example.com" },
  lastSeq: "0",
  workspaceId: null,
};
const invitationId = "e5cc7104-6467-4f19-9ac6-a7b10bbf12e0";
const card = {
  conversationId: "chat-1",
  seq: "1",
  senderId: "2",
  createdAt: "2026-10-22T00:00:00Z",
  body: {
    type: "card",
    schemaVersion: 1,
    kind: "workspace_invitation",
    data: { invitationId, workspaceName: "Test", recipientId: "1" },
    url: "https://attacker.example/execute",
    actions: ["EXECUTE_SCRIPT"],
  },
};
beforeEach(() => {
  request.mockReset();
  Object.defineProperty(document, "hidden", {
    configurable: true,
    value: false,
  });
});
afterEach(cleanup);
describe("minimal chat UI", () => {
  it("retains a failed draft and its request ID when leaving and reopening chat", async () => {
    const sends: string[] = [];
    request.mockImplementation(async (path, options) => {
      if (path === "/chat/conversations") return [chat];
      if (options?.method === "POST") {
        sends.push(JSON.parse(String(options.body)).clientMessageId);
        throw new Error("暂时断线");
      }
      return [];
    });
    const drafts = new ChatDrafts();
    const user = userEvent.setup();
    const view = render(
      <ChatPanel workspace={null} drafts={drafts} onJoined={() => {}} />,
    );
    await user.click(
      await screen.findByRole("button", { name: /小林（lin@example.com）/ }),
    );
    await user.type(
      screen.getByRole("textbox", { name: "消息正文" }),
      "保留这份草稿",
    );
    await user.click(screen.getByRole("button", { name: "发送" }));
    await screen.findByText("暂时断线");
    view.unmount();
    render(<ChatPanel workspace={null} drafts={drafts} onJoined={() => {}} />);
    expect(screen.getByRole("textbox", { name: "消息正文" })).toHaveProperty(
      "value",
      "保留这份草稿",
    );
    await user.click(screen.getByRole("button", { name: "发送" }));
    expect(sends).toHaveLength(2);
    expect(sends[0]).toBe(sends[1]);
  });
  it.each(["DEGRADED", "FAILED"])(
    "renders %s recovery as a non-executable historical system card",
    async (status) => {
      request.mockImplementation(async (path) =>
        path === "/chat/conversations"
          ? [chat]
          : path.endsWith("/messages")
            ? [
                {
                  ...card,
                  senderId: "0",
                  body: {
                    type: "card",
                    schemaVersion: 1,
                    kind: "document_recovery",
                    data: {
                      recoveryId: invitationId,
                      documentId: "123",
                      workspaceId: "7",
                      status,
                    },
                    actions: ["EXECUTE_SCRIPT"],
                    url: "https://attacker.example",
                  },
                },
              ]
            : [],
      );
      const user = userEvent.setup();
      render(<ChatPanel workspace={null} onJoined={() => {}} />);
      await user.click(
        await screen.findByRole("button", { name: /小林（lin@example.com）/ }),
      );
      expect(
        await screen.findByText(
          status === "DEGRADED"
            ? "文档已降级恢复，请检查内容"
            : "文档自动恢复未完成",
        ),
      ).toBeTruthy();
      expect(screen.getByText(/系统通知/)).toBeTruthy();
      expect(screen.getByText(/不代表文档当前状态/)).toBeTruthy();
      expect(
        request.mock.calls.some(
          ([path]) =>
            path.includes("attacker") || path.includes("/invitations/"),
        ),
      ).toBe(false);
    },
  );
  it("uses the fixed Core action and refreshes actual invitation status", async () => {
    let accepted = false;
    request.mockImplementation(async (path) => {
      if (path === "/chat/conversations") return [chat];
      if (path.endsWith("/messages")) return [card];
      if (path === `/invitations/${invitationId}/accept`) {
        accepted = true;
        return true;
      }
      if (path === `/invitations/${invitationId}`)
        return { status: accepted ? "ACCEPTED" : "PENDING", inviteeUserId: 1 };
      return [];
    });
    const joined = vi.fn();
    const user = userEvent.setup();
    render(<ChatPanel workspace={null} onJoined={joined} />);
    await user.click(
      await screen.findByRole("button", { name: /小林（lin@example.com）/ }),
    );
    await user.click(await screen.findByRole("button", { name: "接受邀请" }));
    expect(await screen.findByText("已接受")).toBeTruthy();
    expect(joined).toHaveBeenCalledOnce();
    expect(request).toHaveBeenCalledWith(
      `/invitations/${invitationId}/accept`,
      { method: "POST" },
    );
    expect(request.mock.calls.some(([path]) => path.includes("attacker"))).toBe(
      false,
    );
  });
  it("does not trust the recipient shown in the card", async () => {
    request.mockImplementation(async (path) =>
      path === "/chat/conversations"
        ? [chat]
        : path.endsWith("/messages")
          ? [card]
          : { status: "PENDING", inviteeUserId: 99 },
    );
    const user = userEvent.setup();
    render(<ChatPanel workspace={null} onJoined={() => {}} />);
    await user.click(
      await screen.findByRole("button", { name: /小林（lin@example.com）/ }),
    );
    await screen.findByText("待处理");
    expect(screen.queryByRole("button", { name: "接受邀请" })).toBeNull();
  });
  it("preserves the draft and clientMessageId when retrying an uncertain send", async () => {
    const sends: { text: string; clientMessageId: string }[] = [];
    request.mockImplementation(async (path, options) => {
      if (path === "/chat/conversations") return [chat];
      if (options?.method === "POST") {
        const body = JSON.parse(String(options.body));
        sends.push(body);
        if (sends.length === 1)
          throw new ApiError("REQUEST_TIMEOUT", 0, "timeout");
        return {
          conversationId: "chat-1",
          seq: "1",
          senderId: "1",
          clientMessageId: body.clientMessageId,
          body: { type: "text", text: body.text },
          createdAt: "2026-10-22T00:00:00Z",
        };
      }
      return [];
    });
    const user = userEvent.setup();
    render(<ChatPanel workspace={null} onJoined={() => {}} />);
    await user.click(
      await screen.findByRole("button", { name: /小林（lin@example.com）/ }),
    );
    await user.type(screen.getByRole("textbox", { name: "消息正文" }), "hello");
    await user.click(screen.getByRole("button", { name: "发送" }));
    await screen.findByText(/timeout/);
    expect(
      (screen.getByRole("textbox", { name: "消息正文" }) as HTMLTextAreaElement)
        .value,
    ).toBe("hello");
    await user.click(screen.getByRole("button", { name: "发送" }));
    expect(sends).toHaveLength(2);
    expect(sends[0]).toEqual(sends[1]);
    expect(await screen.findByText("hello")).toBeTruthy();
  });
});
