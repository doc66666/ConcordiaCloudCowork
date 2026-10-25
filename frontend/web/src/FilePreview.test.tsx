// @vitest-environment jsdom
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import FilePreview from "./FilePreview";
import { api } from "./api";
import type { DocumentNode } from "./types";
vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  api: { request: vi.fn() },
}));
vi.mock("./CodeEditor", () => ({
  default: ({ text }: { text: string }) => <pre>{text}</pre>,
}));
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});
it("recovers a failed preview without closing the tab or keeping stale error state", async () => {
  URL.createObjectURL = vi.fn(() => "blob:test");
  URL.revokeObjectURL = vi.fn();
  vi.mocked(api.request)
    .mockRejectedValueOnce(new Error("connection lost"))
    .mockResolvedValueOnce({
      size: 5,
      arrayBuffer: async () => new TextEncoder().encode("hello preview").buffer,
    });
  const node = { id: 1, name: "notes.txt" } as DocumentNode;
  const user = userEvent.setup();
  render(<FilePreview workspaceId={7} node={node} />);
  expect(await screen.findByText("暂时无法预览")).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "重新加载预览" }));
  expect(await screen.findByText("hello preview")).toBeTruthy();
  expect(screen.queryByRole("alert")).toBeNull();
  expect(api.request).toHaveBeenCalledTimes(2);
});
