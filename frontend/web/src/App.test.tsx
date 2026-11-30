// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import App from "./App";
import { api, ApiError } from "./api";
vi.mock("./api", async original => ({
  ...(await original<typeof import("./api")>()),
  api: { refresh: vi.fn(), register: vi.fn(), login: vi.fn(), onSession: () => {} },
}));
beforeEach(() => {
  vi.mocked(api.refresh).mockRejectedValue(new ApiError("UNAUTHORIZED", 401, "login"));
  vi.mocked(api.register).mockReset(); vi.mocked(api.login).mockReset();
});
afterEach(cleanup);

it("registers without automatically logging in, then preserves the email for login", async () => {
  const user = userEvent.setup(); vi.mocked(api.register).mockResolvedValue(true);
  render(<App />);
  await user.click(await screen.findByRole("button", { name: "没有账号？注册" }));
  await user.type(screen.getByLabelText("显示名称"), "Alice");
  await user.type(screen.getByLabelText("邮箱"), "alice@example.test");
  await user.type(screen.getByLabelText("密码"), "test-password-123");
  await user.click(screen.getByRole("button", { name: "注册账号" }));
  expect(await screen.findByRole("status")).toHaveProperty("textContent", "注册成功，请登录。邮箱已为你保留。");
  expect(api.register).toHaveBeenCalledWith("alice@example.test", "test-password-123", "Alice");
  expect(api.login).not.toHaveBeenCalled();
  expect(screen.getByLabelText("邮箱")).toHaveProperty("value", "alice@example.test");
  expect(screen.getByLabelText("密码")).toHaveProperty("value", "");
});

it("keeps registration input on a backend rejection", async () => {
  vi.mocked(api.register).mockRejectedValue(new ApiError("EMAIL_ALREADY_EXISTS", 409, "duplicate"));
  const user = userEvent.setup(); render(<App />);
  await user.click(await screen.findByRole("button", { name: "没有账号？注册" }));
  await user.type(screen.getByLabelText("显示名称"), "Bob");
  await user.type(screen.getByLabelText("邮箱"), "bob@example.test");
  await user.type(screen.getByLabelText("密码"), "test-password-123");
  await user.click(screen.getByRole("button", { name: "注册账号" }));
  expect(await screen.findByText(/这个邮箱已经注册/)).toBeTruthy();
  expect(screen.getByLabelText("显示名称")).toHaveProperty("value", "Bob");
  expect(api.login).not.toHaveBeenCalled();
});
