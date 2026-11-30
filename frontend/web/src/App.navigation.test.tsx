// @vitest-environment jsdom
import { act, cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import App from "./App";
import { api } from "./api";
import type { Session, Workspace } from "./types";
vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  api: {
    refresh: vi.fn(),
    request: vi.fn(),
    logout: vi.fn(),
    onSession: () => {},
  },
}));
vi.mock("./FileBrowser", () => ({
  default: ({
    workspace,
    onDirtyChange,
  }: {
    workspace: Workspace;
    onDirtyChange: (dirty: boolean) => void;
  }) => (
    <section>
      <h2>编辑 {workspace.name}</h2>
      <button onClick={() => onDirtyChange(true)}>模拟未同步修改</button>
    </section>
  ),
}));
vi.mock("./ChatPanel", () => ({ default: () => <h2>聊天页面</h2> }));
const spaces: Workspace[] = [1, 2].map((id) => ({
  id,
  name: `Space ${id}`,
  description: null,
  currentUserRole: "OWNER",
  rowVersion: 0,
}));
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});
it("guards workspace and home navigation without blocking chat over a mounted editor", async () => {
  vi.mocked(api.refresh).mockResolvedValue({} as Session);
  vi.mocked(api.request).mockImplementation(async (path) =>
    path.startsWith("/workspaces?")
      ? spaces
      : spaces.find((s) => path === `/workspaces/${s.id}`),
  );
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
  const user = userEvent.setup();
  render(<App />);
  await act(async () => {
    api.onSession({
      id: 1,
      displayName: "Alice",
      email: "a@example.test",
      accessToken: "test-only-token",
      expiresIn: 3600,
    });
  });
  await user.click(await screen.findByRole("button", { name: "S Space 1" }));
  await user.click(
    await screen.findByRole("button", { name: "模拟未同步修改" }),
  );
  await user.click(screen.getByRole("button", { name: "S Space 2" }));
  expect(screen.getByRole("heading", { name: "编辑 Space 1" })).toBeTruthy();
  expect(confirm).toHaveBeenCalledOnce();
  await user.click(screen.getByRole("button", { name: "聊天与邀请" }));
  expect(screen.getByRole("heading", { name: "聊天页面" })).toBeTruthy();
  expect(confirm).toHaveBeenCalledOnce();
  await user.click(screen.getByRole("button", { name: "全部空间" }));
  expect(confirm).toHaveBeenCalledTimes(2);
  expect(screen.getByRole("heading", { name: "聊天页面" })).toBeTruthy();
  confirm.mockReturnValue(true);
  await user.click(screen.getByRole("button", { name: "S Space 2" }));
  await waitFor(() =>
    expect(screen.getByRole("heading", { name: "编辑 Space 2" })).toBeTruthy(),
  );
});
