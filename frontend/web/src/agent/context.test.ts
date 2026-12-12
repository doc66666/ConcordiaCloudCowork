import { expect, it, vi } from "vitest";
import { AIMessage, HumanMessage, ToolMessage } from "@langchain/core/messages";
import { TaskContext, isContextOverflow } from "./context";

it("compacts complete tool exchanges and pins the current user request without changing the originals", async () => {
  const messages = [new HumanMessage("只创建一次，不重试保存"),
    new AIMessage({ content: "", tool_calls: [{ id: "saved", name: "save_file", args: {} }] }),
    new ToolMessage({ tool_call_id: "saved", content: "saved=true;version=2;" + "正文".repeat(18000) }),
    new AIMessage({ content: "", tool_calls: [{ id: "verify", name: "current_user", args: {} }] }),
    new ToolMessage({ tool_call_id: "verify", content: "verified" })];
  const invoke = vi.fn(async () => new AIMessage(JSON.stringify({ summary: "save_file已保存version=2；不得重复写入。" })));
  const manager = new TaskContext({ model: { invoke }, signal: new AbortController().signal, guard: () => {}, notice: vi.fn(), project: m => m });
  const view = await manager.prepare(messages, "system and tools");
  expect(invoke).toHaveBeenCalled(); expect(view[0].content).toBe(messages[0].content);
  expect(JSON.stringify(view)).toContain("version=2"); expect(JSON.stringify(view).length).toBeLessThan(5000);
  expect(String(messages[2].content).length).toBeGreaterThan(35000);
  for (let i = 0; i < view.length; i++) if (view[i] instanceof ToolMessage)
    expect(view.slice(0, i).some(m => m instanceof AIMessage && m.tool_calls?.some(c => c.id === (view[i] as ToolMessage).tool_call_id))).toBe(true);
});
it("protects unseen schemas, ambiguous writes and mixed batches even during overflow recovery", async () => {
  const invoke = vi.fn(async () => new AIMessage(JSON.stringify({ summary: "unexpected" })));
  const context = new TaskContext({ model: { invoke }, signal: new AbortController().signal,
    guard: () => {}, notice: vi.fn(), project: m => m });
  const task = new HumanMessage("创建空间");
  const create = { id: "write", name: "create_workspace", args: {} };
  const discover = { id: "read", name: "list_mcp_tools", args: {} };
  const schema = new ToolMessage({ tool_call_id: discover.id, name: discover.name, content: '{"tools":[]}' });
  const receipt = new ToolMessage({ tool_call_id: create.id, name: create.name, content: '{"created":true,"id":80}' });
  const single = new AIMessage({ content: "", tool_calls: [create] });
  for (const exchange of [
    [new AIMessage({ content: "", tool_calls: [discover] }), schema],
    [single, new ToolMessage({ tool_call_id: create.id, name: create.name, content: '{"error":"WRITE_UNCERTAIN"}' })],
    [new AIMessage({ content: "", tool_calls: [create, discover] }), receipt, schema],
  ]) {
    await expect(context.prepare([task, ...exchange], "", true)).rejects.toThrow("仍不足");
  }
  expect(invoke).not.toHaveBeenCalled();
  expect(await context.prepare([task, single, receipt], "")).toEqual([task, single, receipt]);
});

it("does not change the context after invalid summarization and propagates cancellation", async () => {
  const invoke = vi.fn(async () => new AIMessage("not json")), signal = new AbortController();
  const manager = new TaskContext({ model: { invoke }, signal: signal.signal, guard: () => signal.signal.throwIfAborted(), notice: vi.fn(), project: m => m });
  const messages = [new HumanMessage("task"), new AIMessage("previous result")];
  await expect(manager.prepare(messages, "", true)).rejects.toThrow("整理失败");
  expect(await manager.prepare(messages, "")).toEqual(messages);
  signal.abort(); await expect(manager.prepare(messages, "", true)).rejects.toThrow();
});
it("only recognizes explicit context errors, never timeout/authentication/ambiguous transport errors", () => {
  expect(isContextOverflow({ status: 400, code: "context_length_exceeded" })).toBe(true);
  expect(isContextOverflow({ status: 400, message: "maximum context length is 32000 tokens" })).toBe(true);
  for (const status of [401, 429, 500]) expect(isContextOverflow({ status, message: "context length" })).toBe(false);
  expect(isContextOverflow(new Error("network timeout"))).toBe(false);
});

it("never turns an undecided cross-session preview into a lasting working summary", async () => {
  const messages = [new HumanMessage("筛选历史"),
    new AIMessage({ content: "", tool_calls: [{ id: "old", name: "list_nodes", args: {} }] }),
    new ToolMessage({ tool_call_id: "old", content: "旧结果".repeat(14000) }),
    new AIMessage({ content: "", tool_calls: [{ id: "browse", name: "read_session_history", args: {} }] }),
    new ToolMessage({ tool_call_id: "browse", name: "read_session_history", content: JSON.stringify({ readId: "page", records: [{ turnId: "unused", question: "NOISE_NOT_SELECTED" }] }) })];
  const invoke = vi.fn(async () => new AIMessage(JSON.stringify({ summary: "已查目录；准备筛选历史。" })));
  const context = new TaskContext({ model: { invoke }, signal: new AbortController().signal, guard: () => {}, notice: vi.fn(), project: m => m });
  const prepared = await context.prepare(messages, "");
  expect(JSON.stringify(invoke.mock.calls)).not.toContain("NOISE_NOT_SELECTED");
  expect(JSON.stringify(prepared)).toContain("NOISE_NOT_SELECTED"); // still available for the pending selection decision
  expect(prepared.at(-1)).toBe(messages.at(-1));
});
