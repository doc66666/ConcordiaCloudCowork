// @vitest-environment jsdom
import { afterEach, beforeEach, it, expect, vi } from "vitest";
import { render, screen, cleanup } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import InviteMember from "./InviteMember";
import { api } from "./api";
vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  api: { request: vi.fn() },
}));
const workspace = {
  id: 7,
  name: "项目",
  description: null,
  currentUserRole: "OWNER" as const,
  rowVersion: 0,
};
beforeEach(() => {
  vi.mocked(api.request).mockReset();
  HTMLDialogElement.prototype.showModal = function () {
    this.setAttribute("open", "");
  };
  HTMLDialogElement.prototype.close = function () {
    this.removeAttribute("open");
  };
});
afterEach(cleanup);
it("sends a standalone invitation with an explicit role and explains where the recipient accepts", async () => {
  vi.mocked(api.request).mockResolvedValue({});
  const user = userEvent.setup();
  render(<InviteMember workspace={workspace} />);
  await user.click(screen.getByRole("button", { name: "邀请成员" }));
  await user.type(screen.getByLabelText("成员邮箱"), "lin@example.test");
  await user.selectOptions(screen.getByLabelText("加入后的角色"), "VIEWER");
  await user.click(screen.getByRole("button", { name: "发送邀请" }));
  expect(api.request).toHaveBeenCalledWith("/workspaces/7/invitations", {
    method: "POST",
    body: JSON.stringify({
      email: "lin@example.test",
      role: "VIEWER",
      expiresInHours: 24,
    }),
  });
  expect(await screen.findByText(/邀请卡片正在投递/)).toBeTruthy();
});
it("retains the invitation input when sending fails and hides entry for viewers", async () => {
  vi.mocked(api.request).mockRejectedValue(new Error("用户尚未注册"));
  const user = userEvent.setup();
  const ui = render(<InviteMember workspace={workspace} />);
  await user.click(screen.getByRole("button", { name: "邀请成员" }));
  await user.type(screen.getByLabelText("成员邮箱"), "missing@example.test");
  await user.click(screen.getByRole("button", { name: "发送邀请" }));
  expect(await screen.findByRole("alert")).toHaveProperty(
    "textContent",
    expect.stringContaining("用户尚未注册"),
  );
  expect(screen.getByLabelText("成员邮箱")).toHaveProperty(
    "value",
    "missing@example.test",
  );
  ui.rerender(
    <InviteMember workspace={{ ...workspace, currentUserRole: "VIEWER" }} />,
  );
  expect(screen.queryByRole("button", { name: "邀请成员" })).toBeNull();
});
