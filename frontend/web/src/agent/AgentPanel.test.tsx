// @vitest-environment jsdom
import { useState } from "react";
import { act, cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { installHistoryBrowser } from "./history.testSupport";
import type { Session, Workspace } from "../types";
import AgentPanel from "./AgentPanel";
import { runAgent } from "./runtime";

vi.mock("./runtime", () => ({ runAgent: vi.fn() }));

const session: Session = {
  id: 11, email: "alice@example.test", displayName: "Alice",
  accessToken: "test-session-token-not-for-model", expiresIn: 3600,
};
const workspace: Workspace = {
  id: 21, name: "Design", description: null, currentUserRole: "OWNER", rowVersion: 1,
};
type RunOptions = Parameters<typeof runAgent>[0];
type RunResult = Awaited<ReturnType<typeof runAgent>>;

function pendingRun() {
  let options!: RunOptions;
  let resolve!: (result: RunResult) => void;
  const promise = new Promise<RunResult>(finish => { resolve = finish; });
  vi.mocked(runAgent).mockImplementationOnce(input => { options = input; return promise; });
  return {
    get options() { return options; },
    emit(event: Parameters<RunOptions["onEvent"]>[0]) { act(() => options.onEvent(event)); },
    async finish(result: RunResult) { await act(async () => { resolve(result); await promise; }); },
  };
}

async function start(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole("button", { name: "设置" }));
  await user.clear(screen.getByLabelText("Agent API Key"));
  await user.type(screen.getByLabelText("Agent API Key"), "test-only-key");
  await user.click(screen.getByRole("button", { name: "返回对话" }));
  await user.type(screen.getByLabelText("希望助手做什么？"), "列出空间文件");
  await waitFor(() => expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(false));
  await user.click(screen.getByRole("button", { name: "发送" }));
}

beforeEach(() => { installHistoryBrowser(); localStorage.clear(); });
afterEach(() => { cleanup(); vi.resetAllMocks(); vi.unstubAllGlobals(); });

it("keeps recovery draft and cleanup notice even when cancellation preceded the response", async () => {
  const run = pendingRun(), user = userEvent.setup(), pending = vi.fn();
  render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} onPendingChange={pending} />);
  await start(user);
  run.emit({ type: "draft", fileId: 45, name: "notes.md", text: "local change", state: "modified" });
  await user.click(screen.getByRole("button", { name: "停止" }));
  run.emit({ type: "draft", fileId: 45, name: "notes.md", text: "local change", state: "uncertain" });
  run.emit({ type: "notice", message: "许可释放等待到期" });
  await run.finish({ status: "cancelled", text: "" });
  expect(screen.getByText("notes.md")).toBeTruthy();
  expect(screen.getByText("保存结果不确定，请下载草稿并核对服务器文件")).toBeTruthy();
  expect(screen.getByRole("button", { name: "下载助手草稿" })).toBeTruthy();
  expect(screen.getByText("许可释放等待到期")).toBeTruthy();
  expect(pending).toHaveBeenLastCalledWith(true);
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
  await user.type(screen.getByLabelText("希望助手做什么？"), "继续修改");
  await user.click(screen.getByRole("button", { name: "发送" }));
  expect(confirm).toHaveBeenCalled(); expect(runAgent).toHaveBeenCalledTimes(1);
  confirm.mockRestore();
});

it("notifies open editors only on confirmed file save and clears unsaved state when the run ends", async () => {
  const run = pendingRun(), user = userEvent.setup(), pending = vi.fn(), changed = vi.fn();
  window.addEventListener("concordia:file-saved", changed);
  try {
    render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} onPendingChange={pending} />);
    await start(user);
    run.emit({ type: "draft", fileId: 45, name: "notes.md", text: "saved text", state: "saved" });
    expect(changed).not.toHaveBeenCalled();
    run.emit({ type: "file-saved", node: { id: 45, workspaceId: workspace.id, rowVersion: 3 } as any });
    expect(changed).toHaveBeenCalledTimes(1);
    expect(changed.mock.calls[0][0].detail.rowVersion).toBe(3);
    await run.finish({ status: "completed", text: "完成" });
    expect(pending).toHaveBeenLastCalledWith(false);
  } finally { window.removeEventListener("concordia:file-saved", changed); }
});

it("dispatches confirmed business changes to refresh the app even after stop, without presenting them as reply text", async () => {
  const run = pendingRun(), user = userEvent.setup(), changed = vi.fn();
  window.addEventListener("concordia:business-changed", changed);
  try {
    render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
    await start(user);
    await user.click(screen.getByRole("button", { name: "停止" }));
    run.emit({ type: "business-changed", workspaceId: 99 });
    expect(changed).toHaveBeenCalledOnce();
    expect(changed.mock.calls[0][0].detail.workspaceId).toBe(99);
    await run.finish({ status: "cancelled", text: "" });
    expect(screen.getByRole("status").textContent).toContain("已停止");
  } finally { window.removeEventListener("concordia:business-changed", changed); }
});

it("appends streamed text, displays tool execution, and passes public identity without the token", async () => {
  const run = pendingRun(), user = userEvent.setup();
  render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
  expect((screen.getByLabelText("希望助手做什么？") as HTMLTextAreaElement).maxLength).toBe(4000);
  await start(user);
  expect(run.options.context).toEqual({
    user: { id: 11, email: "alice@example.test", displayName: "Alice" },
    workspace: { id: 21, name: "Design" },
  });
  expect(JSON.stringify(run.options)).not.toContain(session.accessToken);
  run.emit({ type: "text", text: "当前空间" });
  run.emit({ type: "text", text: "包含两个文件。" });
  expect(screen.getByText("当前空间包含两个文件。").tagName).toBe("P");
  run.emit({ type: "tool", name: "list_nodes", phase: "start", detail: "读取根目录" });
  run.emit({ type: "tool", name: "list_nodes", phase: "end", detail: "返回两个文件" });
  await user.click(screen.getByText(/工具执行记录 ·/));
  expect(screen.getByText("调用 · 查看空间文件")).toBeTruthy();
  expect(screen.getByText("返回 · 查看空间文件")).toBeTruthy();
  expect(screen.getByText("返回两个文件")).toBeTruthy();
  expect(screen.queryByRole("button", { name: "发送" })).toBeNull();
  expect(runAgent).toHaveBeenCalledTimes(1);
  await run.finish({ status: "completed", text: "当前空间包含两个文件。" });
  expect(screen.getByRole("status").textContent).toBe("本次执行完成");
  expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(true);
  await user.type(screen.getByLabelText("希望助手做什么？"), "下一步");
  await waitFor(() => expect((screen.getByRole("button", { name: "发送" }) as HTMLButtonElement).disabled).toBe(false));
});

it("remembers thinking controls per owner and displays separate, collapsible reasoning and tool output while streaming", async () => {
  const run = pendingRun(), user = userEvent.setup();
  const view = render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
  const toggle = () => screen.getByRole("button", { name: "思考模式" });
  expect(toggle().getAttribute("aria-pressed")).toBe("false");
  await user.click(toggle());
  await user.click(screen.getByRole("button", { name: "设置" }));
  await user.selectOptions(screen.getByLabelText("思考模式协议"), "responses");
  await user.click(screen.getByRole("button", { name: "返回对话" }));
  await start(user);
  expect(run.options.config).toMatchObject({ thinking: true, thinkingProtocol: "responses" });
  expect((toggle() as HTMLButtonElement).disabled).toBe(true);
  run.emit({ type: "thinking", text: "分步" });
  const details = view.container.querySelector(".agent-thinking") as HTMLDetailsElement;
  expect(details.open).toBe(false);
  await user.click(details.querySelector("summary")!);
  run.emit({ type: "thinking", text: "摘要" });
  expect(details.open).toBe(true);
  expect(details.querySelector("pre")?.textContent).toBe("分步摘要");
  run.emit({ type: "tool", name: "list_nodes", phase: "start" });
  run.emit({ type: "tool", name: "list_nodes", phase: "end", result: '{"error":"NOT_ALLOWED","body":"<img src=x>"}' });
  await user.click(screen.getByText(/工具执行记录 ·/));
  await user.click(screen.getByText("返回错误"));
  await waitFor(() => expect(view.container.querySelector(".agent-tool-result pre")?.textContent).toContain("NOT_ALLOWED"));
  expect(view.container.querySelector("img")).toBeNull();
  run.emit({ type: "text", text: "无权访问" });
  expect(view.container.querySelector(".agent-markdown")?.textContent).toBe("无权访问");
  await user.click(details.querySelector("summary")!);
  expect(details.open).toBe(false);
  await run.finish({ status: "completed", text: "无权访问" });
  view.unmount();
  const same = render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
  expect(toggle().getAttribute("aria-pressed")).toBe("true");
  same.unmount();
  render(<AgentPanel session={{ ...session, id: 42 }} workspace={workspace} close={vi.fn()} />);
  expect(toggle().getAttribute("aria-pressed")).toBe("false");
});

it("aborts immediately on stop, ignores late streaming, and preserves the partial answer", async () => {
  const run = pendingRun(), user = userEvent.setup();
  render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
  await start(user);
  run.emit({ type: "text", text: "已经收到的内容" });
  await user.click(screen.getByRole("button", { name: "停止" }));
  expect(run.options.signal.aborted).toBe(true);
  run.emit({ type: "text", text: "不应显示的晚到内容" });
  run.emit({ type: "tool", name: "late_tool", phase: "start" });
  expect(screen.queryByText(/不应显示的晚到内容/)).toBeNull();
  expect(screen.queryByText(/late_tool/)).toBeNull();
  expect(screen.queryByRole("button", { name: "发送" })).toBeNull();
  await run.finish({ status: "cancelled", text: "" });
  expect(screen.getByText("已经收到的内容")).toBeTruthy();
  expect(screen.getByRole("status").textContent).toBe("已停止，保留已收到的内容");
});

it.each(["close button", "Escape"])("closing through %s unmounts and aborts the active request", async method => {
  function Host() {
    const [open, setOpen] = useState(true);
    return open ? <AgentPanel session={session} workspace={workspace} close={() => setOpen(false)} /> : <p>Panel closed</p>;
  }
  const run = pendingRun(), user = userEvent.setup();
  render(<Host />);
  await start(user);
  if (method === "Escape") await user.keyboard("{Escape}");
  else await user.click(screen.getByRole("button", { name: "关闭空间助手" }));
  expect(run.options.signal.aborted).toBe(true);
  expect(screen.queryByLabelText("Agent API Key")).toBeNull();
  run.emit({ type: "text", text: "late after close" });
  await run.finish({ status: "cancelled", text: "late after close" });
  expect(screen.getByText("Panel closed")).toBeTruthy();
});

it("aborts on unmount such as logout, without relying on the close button", async () => {
  const run = pendingRun(), user = userEvent.setup();
  const view = render(<AgentPanel session={session} workspace={workspace} close={vi.fn()} />);
  await start(user);
  view.unmount();
  expect(run.options.signal.aborted).toBe(true);
  await run.finish({ status: "cancelled", text: "" });
});

it.each(["user", "workspace"])("isolates account credentials but preserves settings across workspace changes on %s change and ignores the previous result", async change => {
  const run = pendingRun(), user = userEvent.setup(), close = vi.fn();
  const view = render(<AgentPanel session={session} workspace={workspace} close={close} />);
  await start(user);
  run.emit({ type: "text", text: "旧用户或空间的回复" });
  run.emit({ type: "tool", name: "old_tool", phase: "end" });
  view.rerender(<AgentPanel session={change === "user" ? { ...session, id: 12, displayName: "Bob" } : session}
    workspace={change === "workspace" ? { ...workspace, id: 22, name: "Other" } : workspace} close={close} />);
  expect(run.options.signal.aborted).toBe(true);
  expect((screen.getByLabelText("Agent API Key") as HTMLInputElement).value).toBe(change === "user" ? "" : "test-only-key");
  expect((screen.getByLabelText("希望助手做什么？") as HTMLTextAreaElement).value).toBe("");
  expect(screen.queryByText("旧用户或空间的回复")).toBeNull();
  expect(screen.queryByText(/old_tool/)).toBeNull();
  run.emit({ type: "text", text: "晚到的旧回复" });
  await run.finish({ status: "completed", text: "晚到的旧回复" });
  expect(screen.queryByText("晚到的旧回复")).toBeNull();
  expect(screen.getByRole("status").textContent).toBe("准备就绪");
});

it("a late previous run cannot replace a new run's answer or reset its busy state", async () => {
  const oldRun = pendingRun(), newRun = pendingRun(), user = userEvent.setup(), close = vi.fn();
  const view = render(<AgentPanel session={session} workspace={workspace} close={close} />);
  await start(user);
  view.rerender(<AgentPanel session={session} workspace={{ ...workspace, id: 22 }} close={close} />);
  await start(user);
  newRun.emit({ type: "text", text: "新空间的回复" });
  oldRun.emit({ type: "text", text: "旧空间的迟到数据" });
  await oldRun.finish({ status: "completed", text: "旧空间的最终回复" });
  expect(screen.getByText("新空间的回复")).toBeTruthy();
  expect(screen.queryByText(/旧空间/)).toBeNull();
  expect(screen.queryByRole("button", { name: "发送" })).toBeNull();
  expect(newRun.options.signal.aborted).toBe(false);
  await newRun.finish({ status: "completed", text: "新空间的最终回复" });
  expect(screen.getByText("新空间的最终回复")).toBeTruthy();
  expect(screen.getByRole("status").textContent).toBe("本次执行完成");
});
