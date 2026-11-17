// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HumanMessage } from "@langchain/core/messages";
import AgentSessions from "./AgentSessions";
import { agentHistory, historyMessage } from "./history";
import { installHistoryBrowser } from "./history.testSupport";

beforeEach(installHistoryBrowser);
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it("creates and switches sessions, restores original records on remount, and grants only chosen source IDs", async () => {
  const source = await agentHistory.create(11, 21, "接口设计讨论");
  const message = historyMessage(new HumanMessage("原始约定：失败保留草稿。"));
  await agentHistory.putTurn(11, { id: crypto.randomUUID(), sessionId: source.id, ownerId: 11,
    createdAt: Date.now(), status: "completed", messages: [message] });
  await agentHistory.create(12, 21, "另一个用户的私人会话");
  const ready = vi.fn(), onSwitch = vi.fn(), user = userEvent.setup();
  const props = { ownerId: 11, workspaceId: 21, disabled: false, revision: 0, onReady: ready, onSwitch };
  let view = render(<AgentSessions {...props} />);
  await waitFor(() => expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ sessionId: source.id })));
  expect(screen.queryByText("另一个用户的私人会话")).toBeNull();
  await user.click(screen.getByText(/会话资料/));
  await user.click(screen.getByText("原始执行记录"));
  await user.click(screen.getByText(/原始约定：失败保留草稿。 ·/));
  expect(screen.getByText(message.content)).toBeTruthy();
  await user.click(screen.getByRole("button", { name: "新建会话" }));
  await waitFor(() => expect((screen.getByLabelText("当前 Agent 会话") as HTMLSelectElement).value).not.toBe(source.id));
  const targetId = (screen.getByLabelText("当前 Agent 会话") as HTMLSelectElement).value;
  await user.click(screen.getByText("引用其他会话"));
  await user.click(screen.getByRole("checkbox", { name: /接口设计讨论/ }));
  await waitFor(() => expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ sessionId: targetId, allowedSessionIds: [source.id] })));
  await user.click(screen.getByRole("checkbox", { name: "下次执行前整理历史与引用" }));
  expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ compact: true }));
  view.unmount(); view = render(<AgentSessions {...props} />);
  await waitFor(() => expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ sessionId: targetId, allowedSessionIds: [source.id], compact: false })));
  await user.selectOptions(screen.getByLabelText("当前 Agent 会话"), source.id);
  await waitFor(() => expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ sessionId: source.id })));
  expect(onSwitch).toHaveBeenCalled();
  expect(screen.getByText(/会话资料 · 1 轮记录/)).toBeTruthy();
});

it("shows exact reference provenance and retention, and removes a reference without deleting source history", async () => {
  const source = await agentHistory.create(11, 21, "保存策略");
  const target = await agentHistory.create(11, 21, "当前工作");
  const message = historyMessage(new HumanMessage("不可覆盖未确认的版本。"));
  await agentHistory.update(11, target.id, { allowedSessionIds: [source.id], references: [{ id: "ref-1", sourceSessionId: source.id,
    sourceTitle: source.title, sourceWorkspaceId: 21, sourceTurnId: "turn-1", sourceTurnStatus: "completed", message,
    reason: "并发保存规则", selectedAt: Date.now(), mode: "summary", summary: "先确认版本" }] });
  const ready = vi.fn(), user = userEvent.setup();
  render(<AgentSessions ownerId={11} workspaceId={21} disabled={false} revision={0} onReady={ready} onSwitch={vi.fn()} />);
  // Both fixtures can share a millisecond; choose explicitly rather than relying on UUID tie ordering.
  await waitFor(() => expect(ready.mock.lastCall?.[0]).toBeTruthy());
  await user.selectOptions(screen.getByLabelText("当前 Agent 会话"), target.id);
  await waitFor(() => expect(ready).toHaveBeenLastCalledWith(expect.objectContaining({ sessionId: target.id })));
  await user.click(screen.getByText(/会话资料/));
  await user.click(screen.getByText("保存策略 · 使用摘要"));
  expect(screen.getByText(message.content)).toBeTruthy();
  expect(screen.getByText(/来源会话：/).textContent).toContain(source.id);
  await user.click(screen.getByRole("button", { name: "移除这条引用" }));
  await waitFor(() => expect(screen.getByText(/会话资料 · 0 轮记录 · 0 条引用/)).toBeTruthy());
  expect((await agentHistory.get(11, source.id)).title).toBe("保存策略");
});
