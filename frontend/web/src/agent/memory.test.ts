import { beforeEach, afterEach, expect, it, vi } from "vitest";
import { AIMessage, HumanMessage, ToolMessage } from "@langchain/core/messages";
import { AgentHistoryStore, historyMessage, withAgentSessionLock, type HistoryTurn } from "./history";
import { SessionMemory, type MemoryOptions } from "./memory";
import { installHistoryBrowser } from "./history.testSupport";

beforeEach(installHistoryBrowser);

it("keeps image inputs in the current request without counting base64 as text history", async () => {
  const f = await setup();
  const image = new ToolMessage({ tool_call_id: "image-1", name: "call_mcp_tool", content: [
    { type: "text", text: "收到图片，仅在本轮可用。" }, { type: "image_url", image_url: { url: "data:image/png;base64," + "A".repeat(200000) } },
  ] });
  const context = f.memory.buildContext([image]);
  expect(context.at(-1)?.content).toEqual(image.content);
  expect(historyMessage(image).content).toBe("收到图片，仅在本轮可用。");
});
afterEach(() => vi.unstubAllGlobals());

async function setup(text = "保存失败必须保留原始草稿。", extra: Partial<MemoryOptions> = {}) {
  const store = new AgentHistoryStore("test-" + crypto.randomUUID());
  const source = await store.create(11, 21, "文件保存设计");
  const target = await store.create(11, 21, "实现断线恢复");
  const message = historyMessage(new HumanMessage(text));
  const turn: HistoryTurn = { id: crypto.randomUUID(), ownerId: 11, sessionId: source.id, createdAt: Date.now(), status: "completed", messages: [message] };
  await store.putTurn(11, turn);
  const notice = vi.fn(), controller = new AbortController();
  const memory = new SessionMemory(store, 11, 21, { sessionId: target.id, allowedSessionIds: [source.id], ...extra },
    () => controller.signal.throwIfAborted(), notice);
  await memory.start("请参考原会话继续");
  const [read, select] = memory.tools(vi.fn());
  const readSource = (cursor: string | null = null) => read.invoke({ sessionId: source.id, cursor, limit: 5 });
  const selectMessage = () => select.invoke({ sessionId: source.id, messageIds: [message.id], reason: "保留失败处理约定" });
  return { store, source, target, message, turn, memory, notice, controller, read, select, readSource, selectMessage };
}

it("persists across repository instances, separates accounts, and rejects foreign reads/writes", async () => {
  const { store, source, turn } = await setup();
  expect(await store.list(12)).toEqual([]);
  await expect(store.get(12, source.id)).rejects.toThrow("不属于");
  await expect(store.turns(12, source.id)).rejects.toThrow("不属于");
  await expect(store.update(12, source.id, { title: "attack" })).rejects.toThrow("不属于");
  await expect(store.putTurn(12, { ...turn, ownerId: 12 })).rejects.toThrow();
  await expect(store.remove(12, source.id)).rejects.toThrow();
  const name = "reopen-" + crypto.randomUUID(), first = new AgentHistoryStore(name);
  const saved = await first.create(11, null, "持续会话");
  expect((await new AgentHistoryStore(name).get(11, saved.id)).title).toBe("持续会话");
});

it("selects only read originals, preserves provenance, deduplicates, and compacts the exploratory tool output", async () => {
  const f = await setup();
  expect(JSON.parse(await f.selectMessage()).error).toBe("HISTORY_UNAVAILABLE");
  const output = await f.readSource();
  expect(JSON.parse(output).records[0]).toMatchObject({ turnId: f.turn.id, question: f.message.content });
  expect(JSON.parse(await f.selectMessage()).status).toBe("added");
  await f.selectMessage();
  const session = await f.store.get(11, f.target.id);
  expect(session.references).toHaveLength(1);
  expect(session.references[0]).toMatchObject({ sourceSessionId: f.source.id, sourceTitle: "文件保存设计", message: f.message, mode: "original" });
  const context = f.memory.buildContext([new ToolMessage({ name: "read_session_history", tool_call_id: "read-1", content: output })]);
  expect(String(context[0].content)).toContain(f.message.content);
  expect(String(context[0].content)).toContain(f.source.id);
  expect(context[1]).toMatchObject({ tool_call_id: "read-1", content: expect.stringContaining("已完成历史选择") });
  const reread = await f.readSource();
  const nextContext = f.memory.buildContext([new ToolMessage({ name: "read_session_history", tool_call_id: "read-2", content: reread })]);
  expect(String(nextContext[1].content)).toContain(f.message.content); // A fresh read must not be pruned as an old exploration.
  await f.store.remove(11, f.source.id);
  expect((await f.store.get(11, f.target.id)).references[0].message.content).toBe(f.message.content);
  const continued = new SessionMemory(f.store, 11, 21, { sessionId: f.target.id, allowedSessionIds: [f.source.id] }, () => {}, vi.fn());
  await continued.start("来源删除后继续核实引用");
  expect(String(continued.buildContext([])[0].content)).toContain(f.message.content);
});

it("requires explicit user selection and cannot invent records or override owner IDs", async () => {
  const f = await setup(), unselected = await f.store.create(11, 21);
  expect(JSON.parse(await f.read.invoke({ sessionId: unselected.id, cursor: null, limit: 5 })).error).toBe("HISTORY_UNAVAILABLE");
  await f.readSource();
  expect(JSON.parse(await f.select.invoke({ sessionId: f.source.id, messageIds: ["fake"], reason: "test" })).error).toBe("HISTORY_UNAVAILABLE");
  await expect(f.select.invoke({ sessionId: f.source.id, messageIds: [f.message.id], reason: "test", ownerId: 99 })).rejects.toThrow();
  const foreign = await f.store.create(99, 21);
  const bad = new SessionMemory(f.store, 11, 21, { sessionId: f.target.id, allowedSessionIds: [foreign.id] }, () => {}, vi.fn());
  await expect(bad.start("test")).rejects.toThrow("不属于");
});

it("selects useful turns and removes unselected previews from the same page", async () => {
  const f = await setup();
  const extra = historyMessage(new HumanMessage("第二条也要根据任务决定，不能被第一条选择误删。"));
  await f.store.putTurn(11, { ...f.turn, id: "unrelated", createdAt: f.turn.createdAt + 1, messages: [extra] });
  const output = await f.readSource(), result = JSON.parse(output);
  expect(result.records).toHaveLength(2);
  expect(JSON.parse(await f.selectMessage()).status).toBe("added");
  const context = f.memory.buildContext([new ToolMessage({ name: "read_session_history", tool_call_id: "read", content: output })]);
  expect(JSON.stringify(context.map(m => m.content))).not.toContain(extra.content);
  const selected = await f.select.invoke({ sessionId: f.source.id, messageIds: [extra.id], reason: "第二个约束" });
  expect(JSON.parse(selected).status).toBe("added");
});

it("labels omitted historical reads as successful historical receipts, never a failed live read", async () => {
  const f = await setup(); const result = await f.readSource();
  await f.memory.record([new ToolMessage({ name: "read_session_history", tool_call_id: "old-read", content: result })]);
  await f.memory.finish("completed");
  const next = new SessionMemory(f.store,11,21,{sessionId:f.target.id,allowedSessionIds:[f.source.id]},()=>{},vi.fn());
  await next.start("继续挑选");
  const context = String(next.buildContext([])[0].content);
  expect(context).toContain("historical_read_receipt"); expect(context).toContain("previously_returned");
  expect(context).not.toContain("历史读取结果不重复展开；请按来源重新读取。");
  const [read] = next.tools(vi.fn());
  const fresh = JSON.parse(await read.invoke({sessionId:f.source.id,cursor:null,limit:1}));
  expect(fresh.records[0].question).toBe(f.message.content);
});

it("stores a selected full snapshot locally, expands details in bounded pages and enforces snapshot storage budget", async () => {
  const f = await setup("甲".repeat(18000));
  const first = JSON.parse(await f.readSource());
  expect(first.records[0].question).toHaveLength(700);
  expect(first.records[0].questionTruncated).toBe(true);
  expect(JSON.parse(await f.selectMessage()).status).toBe("added");
  const ref = (await f.store.get(11, f.target.id)).references[0];
  const [, , detail] = f.memory.tools(vi.fn());
  let offset = 0, original = "";
  do {
    const page = JSON.parse(await detail.invoke({ referenceId: ref.id, messageId: f.message.id, offset }));
    expect(page.records).toHaveLength(1); original += page.records[0].text; offset = page.nextOffset;
  } while (offset !== null);
  expect(original).toBe(f.message.content);
  const big = await setup("乙".repeat(1500000));
  await big.readSource();
  expect(JSON.parse(await big.selectMessage()).message).toContain("超过限制");
  expect((await big.store.get(11, big.target.id)).references).toEqual([]);
});

it.each(["keep", "summarize", "drop"] as const)("applies the model's %s decision without deleting original references", async action => {
  const f = await setup(undefined, { compact: true });
  await f.readSource(); await f.selectMessage();
  const ref = (await f.store.get(11, f.target.id)).references[0];
  const invoke = vi.fn().mockResolvedValue(new AIMessage(JSON.stringify({ summary: "约定失败保留草稿。",
    references: [{ id: ref.id, action, summary: action === "summarize" ? "失败保留草稿" : "" }] })));
  await f.memory.compact({ invoke }, f.controller.signal);
  const stored = (await f.store.get(11, f.target.id)).references[0];
  expect(stored.mode).toBe(action === "keep" ? "original" : action === "drop" ? "dropped" : "summary");
  expect(stored.message).toEqual(f.message);
  const context = String(f.memory.buildContext([])[0].content);
  expect(context).toContain(ref.id); // Even dropped bodies retain a recoverable index.
  const data = JSON.parse(context.replace("【会话参考资料】\n", "").replace("\n【参考资料结束】", ""));
  if (action === "drop") expect(data.references).toEqual([]);
  if (action === "summarize") expect(context).toContain("失败保留草稿");
});

it.each(["not-json", JSON.stringify({ summary: "x", references: [{ id: "invented", action: "drop", summary: "" }] })])(
  "keeps references unchanged when compaction fails validation", async output => {
    const f = await setup(undefined, { compact: true });
    await f.readSource(); await f.selectMessage();
    const before = await f.store.get(11, f.target.id);
    await f.memory.compact({ invoke: vi.fn().mockResolvedValue(new AIMessage(output)) }, f.controller.signal);
    expect((await f.store.get(11, f.target.id)).references).toEqual(before.references);
    expect(f.notice).toHaveBeenLastCalledWith(expect.stringContaining("未成功"));
  });

it("auto-compacts old turns while keeping their original records and does not expose an orphan tool as live protocol", async () => {
  const f = await setup();
  await f.memory.record([new AIMessage("大段".repeat(13000)), new ToolMessage({ tool_call_id: "old", content: "未确认结果" })]);
  await f.memory.finish("failed");
  const next = new SessionMemory(f.store, 11, 21, { sessionId: f.target.id, allowedSessionIds: [] }, () => {}, f.notice);
  await next.start("继续");
  const invoke = vi.fn().mockResolvedValue(new AIMessage(JSON.stringify({ summary: "之前任务失败，操作结果未确认。", references: [] })));
  await next.compact({ invoke }, new AbortController().signal);
  expect(invoke).toHaveBeenCalledTimes(2);
  expect((await f.store.turns(11, f.target.id))[0].messages[1].content).toHaveLength(26000);
  expect(next.buildContext([])).toHaveLength(1);
  expect(String(next.buildContext([])[0].content)).toContain("之前任务失败");
});

it("marks abandoned runs interrupted and preserves cancelled partial replies without replaying operations", async () => {
  const f = await setup();
  await f.memory.record([new AIMessage({ content: "", tool_calls: [{ id: "write", name: "save_file", args: {} }] })]);
  const next = new SessionMemory(f.store, 11, 21, { sessionId: f.target.id, allowedSessionIds: [] }, () => {}, vi.fn());
  await next.start("继续检查"); next.recordPartial("部分回复"); await next.finish("cancelled");
  const turns = await f.store.turns(11, f.target.id);
  expect(turns.map(t => t.status)).toEqual(["interrupted", "cancelled"]);
  expect(turns[1].partialAnswer).toBe("部分回复");
  expect(String(next.buildContext([])[0].content)).toContain("不自动重做");
});

it("enforces a cross-tab session lock and releases it after failure", async () => {
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  const first = withAgentSessionLock(11, "session", () => wait);
  await expect(withAgentSessionLock(11, "session", async () => "bad")).rejects.toThrow("另一个页面");
  expect(await withAgentSessionLock(11, "other", async () => "ok")).toBe("ok");
  release(); await first;
  await expect(withAgentSessionLock(11, "session", async () => { throw new Error("failed"); })).rejects.toThrow();
  expect(await withAgentSessionLock(11, "session", async () => "released")).toBe("released");
});

it("reports unavailable storage instead of silently claiming history was saved", async () => {
  vi.stubGlobal("indexedDB", undefined);
  await expect(new AgentHistoryStore().create(11, 21)).rejects.toThrow("未能保存");
});
