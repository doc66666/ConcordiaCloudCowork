import { beforeEach, afterEach, expect, it, vi } from "vitest";
import { AIMessage, HumanMessage, ToolMessage } from "@langchain/core/messages";
import { AgentHistoryStore, historyMessage } from "./history";
import { SessionMemory } from "./memory";
import { installHistoryBrowser } from "./history.testSupport";

beforeEach(installHistoryBrowser);
afterEach(() => vi.unstubAllGlobals());
async function setup() {
  const store = new AgentHistoryStore("progressive-" + crypto.randomUUID());
  const source = await store.create(1, 2, "来源"), target = await store.create(1, 2, "目标");
  for (let i = 0; i < 7; i++) await store.putTurn(1, { id: "turn-" + i, ownerId: 1, sessionId: source.id,
    createdAt: i, status: "completed", messages: [historyMessage(new HumanMessage("question-" + i)),
      historyMessage(new AIMessage({ content: "", tool_calls: [{ id: "call-" + i, name: "save_file", args: { text: "private-argument-" + i } }] })),
      historyMessage(new ToolMessage({ tool_call_id: "call-" + i, name: "save_file", content: "exact-output-" + i + "正文".repeat(9000) })),
      historyMessage(new AIMessage("answer-" + i))] });
  const memory = new SessionMemory(store, 1, 2, { sessionId: target.id, allowedSessionIds: [source.id] }, () => {}, vi.fn());
  await memory.start("挑选相关项目资料");
  const [read, select, details] = memory.tools(vi.fn());
  return { store, source, target, memory, read, select, details };
}
it("browses at most five Q&A turns, selectively keeps one, evicts noise and persists the cursor", async () => {
  const f = await setup();
  await expect(f.read.invoke({ sessionId: f.source.id, cursor: null, limit: 6 })).rejects.toThrow();
  const output = await f.read.invoke({ sessionId: f.source.id, cursor: null, limit: 5 }), page = JSON.parse(output);
  expect(page.records).toHaveLength(5); expect(page.nextCursor).toBe("5:0");
  expect(output).toContain("answer-0"); expect(output).not.toContain("exact-output"); expect(output).not.toContain("private-argument");
  await f.select.invoke({ sessionId: f.source.id, readId: page.readId, turnIds: ["turn-2"], reason: "相关约定" });
  const context = JSON.stringify(f.memory.buildContext([new ToolMessage({ name: "read_session_history", tool_call_id: "read", content: output })]));
  expect(context).toContain("question-2"); expect(context).not.toContain("question-0"); expect(context).not.toContain("answer-4");
  const next = JSON.parse(await f.read.invoke({ sessionId: f.source.id, cursor: page.nextCursor, limit: 5 }));
  expect(next.records).toHaveLength(2);
  await f.select.invoke({ sessionId: f.source.id, readId: next.readId, turnIds: [], reason: "其余无用" });
  expect((await f.store.get(1, f.target.id)).historyCursors?.[f.source.id]).toBeNull();
  expect((await f.store.get(1, f.target.id)).references).toHaveLength(1);
});
it("evicts an undecided old page on advance and preserves successful read receipts", async () => {
  const f = await setup(), old = await f.read.invoke({ sessionId: f.source.id, cursor: null });
  const next = await f.read.invoke({ sessionId: f.source.id, cursor: "5:0" });
  const context = f.memory.buildContext([old, next].map((content, i) => new ToolMessage({ name: "read_session_history", tool_call_id: String(i), content })));
  expect(String(context[1].content)).not.toContain("question-0"); expect(String(context[1].content)).toContain("previously_returned");
  expect(String(context[2].content)).toContain("question-5");
});
it("recovers exact tool outputs from a dropped reference after reload and source deletion", async () => {
  const f = await setup(), page = JSON.parse(await f.read.invoke({ sessionId: f.source.id, cursor: null }));
  await f.select.invoke({ sessionId: f.source.id, readId: page.readId, turnIds: ["turn-2"], reason: "核对保存" });
  const ref = (await f.store.get(1, f.target.id)).references[0];
  await f.memory.compact({ invoke: async () => new AIMessage(JSON.stringify({ summary: "之前已保存", references: [{ id: ref.id, action: "drop", summary: "" }] })) }, new AbortController().signal, true);
  await f.memory.finish("completed"); await f.store.remove(1, f.source.id);
  const resumed = new SessionMemory(f.store, 1, 2, { sessionId: f.target.id, allowedSessionIds: [f.source.id] }, () => {}, vi.fn());
  await resumed.start("核对工具的实际保存结果");
  const data = String(resumed.buildContext([])[0].content);
  expect(data).toContain(ref.id); expect(data).not.toContain("exact-output");
  const [, , detail] = resumed.tools(vi.fn());
  const index = JSON.parse(await detail.invoke({ referenceId: ref.id }));
  const tool = index.records.find((r: { role: string }) => r.role === "tool");
  let offset: number | null = 0, raw = "", previous = "";
  do {
    const output = await detail.invoke({ referenceId: ref.id, messageId: tool.messageId, offset });
    const page = JSON.parse(output); expect(page.records[0].text.length).toBeLessThanOrEqual(8000);
    if (previous) {
      await resumed.record([new AIMessage("继续读取下一页")]);
      expect(String(resumed.buildContext([new ToolMessage({ name: "read_session_details", tool_call_id: "previous", content: previous })])[1].content)).toBe(previous);
    }
    raw += page.records[0].text; offset = page.nextOffset; previous = output;
  } while (offset !== null);
  expect(raw).toBe(ref.turnSnapshot!.messages.find(m => m.role === "tool")!.content);
  const denied = new SessionMemory(f.store, 1, 2, { sessionId: f.target.id, allowedSessionIds: [] }, () => {}, vi.fn());
  await denied.start("取消授权后读取");
  expect(JSON.parse(await denied.tools(vi.fn())[2].invoke({ referenceId: ref.id })).error).toBe("HISTORY_UNAVAILABLE");
});
