// @vitest-environment jsdom
import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, expect, it } from "vitest";
import { AgentReply, SavedConversation } from "./AgentConversation";
import type { HistoryTurn } from "./history";
afterEach(cleanup);

it("renders Markdown without executing HTML, loading remote images or enabling unsafe links", () => {
  const view = render(<AgentReply text={'## 保存清单\n\n- **保留草稿**\n\n```ts\nawait saveFile();\n```\n\n<script>alert(1)</script>\n\n![跟踪图片](https://tracker.invalid/pixel)\n\n[危险链接](javascript:alert%281%29)\n\n[文档](https://example.test/docs)'} />);
  expect(screen.getByRole("heading", { name: "保存清单" })).toBeTruthy();
  expect(view.container.querySelector("strong")?.textContent).toBe("保留草稿");
  expect(view.container.querySelector("pre code")?.textContent).toContain("await saveFile()");
  expect(view.container.querySelectorAll("script,img")).toHaveLength(0);
  expect(screen.queryByRole("link", { name: "危险链接" })).toBeNull();
  expect(screen.getByRole("link", { name: "文档" }).getAttribute("rel")).toContain("noopener");
});

it("restores cancelled accumulated output once instead of repeating prior model steps", () => {
  const turn: HistoryTurn = { id: "t", sessionId: "s", ownerId: 11, createdAt: 1, status: "cancelled",
    messages: [{ id: "u", role: "user", content: "帮我整理", createdAt: 1 },
      { id: "a", role: "assistant", content: "我先读取。", createdAt: 2 },
      { id: "tool", role: "tool", name: "read_session_history", content: '{"privateDetails":"原始内容"}', createdAt: 3 }],
    partialAnswer: "我先读取。收到部分资料。" };
  const view = render(<SavedConversation turns={[turn]} />);
  expect(screen.getByText("我先读取。收到部分资料。")).toBeTruthy();
  expect(screen.queryByText("我先读取。")).toBeNull();
  expect(screen.getByText("已停止")).toBeTruthy();
  expect((view.container.querySelector("details") as HTMLDetailsElement).open).toBe(false);
  expect(view.container.querySelector(".agent-markdown")?.textContent).not.toContain("privateDetails");
});
