import { beforeEach, afterEach, expect, it, vi } from "vitest";
import { HumanMessage } from "@langchain/core/messages";
import { AgentHistoryStore, historyMessage } from "./history";
import { installHistoryBrowser } from "./history.testSupport";
import { runAgent, type AgentEvent, type BusinessClient } from "./runtime";

beforeEach(installHistoryBrowser);
afterEach(() => vi.unstubAllGlobals());
const config = { baseUrl: "https://model.test/v1", model: "test-model", apiKey: "private-test-key-must-not-persist" };
const context = { user: { id: 11, email: "alice@example.test", displayName: "Alice" }, workspace: { id: 21, name: "Design" } };
function response(content: string | { name: string; args: object }) {
  const delta = typeof content === "string" ? { role: "assistant", content } : { role: "assistant", tool_calls: [{ index: 0,
    id: "call-" + crypto.randomUUID(), type: "function", function: { name: content.name, arguments: JSON.stringify(content.args) } }] };
  return new Response(`data: ${JSON.stringify({ id: crypto.randomUUID(), object: "chat.completion.chunk", created: 0,
    model: "test-model", choices: [{ index: 0, delta, finish_reason: null }] })}\n\ndata: [DONE]\n\n`,
  { headers: { "Content-Type": "text/event-stream" } });
}
async function setup() {
  const store = new AgentHistoryStore("runtime-" + crypto.randomUUID());
  const source = await store.create(11, 21, "保存规则");
  const target = await store.create(11, 21);
  const message = historyMessage(new HumanMessage("保存失败时保留草稿，不能直接重试上传。"));
  await store.putTurn(11, { id: crypto.randomUUID(), sessionId: source.id, ownerId: 11, createdAt: Date.now(), status: "completed", messages: [message] });
  const request = vi.fn().mockResolvedValue([]);
  const client: BusinessClient = { currentUserId: () => "11", request };
  const events: AgentEvent[] = [], controller = new AbortController();
  const options = { config, context, client, prompt: "参考保存规则继续", signal: controller.signal,
    onEvent: (e: AgentEvent) => events.push(e), memory: { sessionId: target.id, allowedSessionIds: [source.id], store } };
  return { store, source, target, message, client, request, events, controller, options };
}

it("runs real LangGraph read → select → answer, restores the next turn, and persists no provider credentials", async () => {
  const f = await setup();
  const network = vi.fn<typeof fetch>()
    .mockResolvedValueOnce(response({ name: "read_session_history", args: { sessionId: f.source.id, cursor: null, limit: 5 } }))
    .mockResolvedValueOnce(response({ name: "select_session_context", args: { sessionId: f.source.id, messageIds: [f.message.id], reason: "遵守失败规则" } }))
    .mockResolvedValueOnce(response("已经引用原文。"))
    .mockResolvedValueOnce(response("继续遵守原会话规则。"));
  vi.stubGlobal("fetch", network);
  expect(await runAgent(f.options)).toMatchObject({ text: "已经引用原文。", status: "completed" });
  const third = JSON.parse(String(network.mock.calls[2][1]?.body));
  expect(third.messages[1].content).toContain(f.message.content);
  expect(third.messages[1].content).toContain(f.source.id);
  expect(third.messages.filter((m: any) => m.role === "tool")[0].content).not.toContain(f.message.content);
  expect(third.messages.filter((m: any) => m.role === "tool")[0].tool_call_id).toBeTruthy();
  const history = await f.store.turns(11, f.target.id);
  expect(history[0].messages.map(m => m.role)).toEqual(["user", "assistant", "tool", "assistant", "tool", "assistant"]);
  expect(history[0].status).toBe("completed");
  expect(history[0].messages[2].content).toContain(f.message.content); // Original tool output remains on disk.
  const restoredStore = f.options.memory.store;
  expect(await runAgent({ ...f.options, prompt: "继续", memory: { ...f.options.memory, store: restoredStore } })).toMatchObject({ status: "completed" });
  const fourth = JSON.parse(String(network.mock.calls[3][1]?.body));
  expect(fourth.messages[1].content).toContain("已经引用原文。");
  expect(fourth.messages[1].content).toContain("保存规则");
  expect((await f.store.turns(11, f.target.id))).toHaveLength(2);
  const persisted = JSON.stringify([await f.store.list(11), await f.store.turns(11, f.target.id)]);
  expect(persisted).not.toContain(config.apiKey);
  expect(persisted).not.toContain(config.baseUrl);
  expect(f.request).not.toHaveBeenCalled();
});

it("uses compaction decisions in the next model request without streaming the compressor JSON to the UI", async () => {
  const f = await setup();
  const ref = { id: "ref-to-drop", sourceSessionId: f.source.id, sourceTitle: f.source.title, sourceWorkspaceId: 21,
    sourceTurnId: "source-turn", sourceTurnStatus: "completed" as const, message: f.message, reason: "背景", selectedAt: Date.now(), mode: "original" as const };
  await f.store.update(11, f.target.id, { references: [ref] });
  const network = vi.fn<typeof fetch>()
    .mockResolvedValueOnce(response(JSON.stringify({ summary: "", references: [{ id: ref.id, action: "drop", summary: "" }] })))
    .mockResolvedValueOnce(response("开始新的任务。"));
  vi.stubGlobal("fetch", network);
  await runAgent({ ...f.options, memory: { ...f.options.memory, compact: true } });
  expect(f.events.filter(e => e.type === "text")).toEqual([{ type: "text", text: "开始新的任务。" }]);
  const memory = JSON.parse(JSON.parse(String(network.mock.calls[1][1]?.body)).messages[1].content.replace("【会话参考资料】\n", "").replace("\n【参考资料结束】", ""));
  expect(memory.references).toEqual([]); expect(memory.referenceIndex[0].referenceId).toBe(ref.id);
  expect((await f.store.get(11, f.target.id)).references[0]).toMatchObject({ mode: "dropped", message: f.message });
});

it("saves cancellation and partial text, then continues without replaying an incomplete tool call", async () => {
  const f = await setup();
  vi.stubGlobal("fetch", vi.fn<typeof fetch>().mockImplementation(async (_input, init) => {
    const encoder = new TextEncoder();
    return new Response(new ReadableStream({ start(stream) {
      stream.enqueue(encoder.encode(`data: ${JSON.stringify({ id: "partial", object: "chat.completion.chunk", model: "test-model",
        choices: [{ index: 0, delta: { role: "assistant", content: "正在分析" }, finish_reason: null }] })}\n\n`));
      init?.signal?.addEventListener("abort", () => stream.error(new DOMException("Aborted", "AbortError")), { once: true });
    } }), { headers: { "Content-Type": "text/event-stream" } });
  }));
  const result = await runAgent({ ...f.options, onEvent: event => { f.events.push(event); if (event.type === "text") f.controller.abort(); } });
  expect(result.status).toBe("cancelled");
  const turns = await f.store.turns(11, f.target.id);
  expect(turns[0]).toMatchObject({ status: "cancelled", partialAnswer: "正在分析" });
  const network = vi.fn<typeof fetch>().mockResolvedValue(response("上次已停止。")); vi.stubGlobal("fetch", network);
  await runAgent({ ...f.options, prompt: "检查上次状态", signal: new AbortController().signal });
  const body = JSON.parse(String(network.mock.calls[0][1]?.body));
  expect(body.messages[1].content).toContain("cancelled");
  expect(body.messages.some((m: any) => m.role === "tool")).toBe(false);
  expect(f.request).not.toHaveBeenCalled();
});

it("rejects foreign session IDs and storage failures before reaching the model or business APIs", async () => {
  const f = await setup(), foreign = await f.store.create(12, 21);
  const network = vi.fn<typeof fetch>(); vi.stubGlobal("fetch", network);
  await expect(runAgent({ ...f.options, memory: { ...f.options.memory, sessionId: foreign.id } })).rejects.toThrow("不属于");
  expect(network).not.toHaveBeenCalled(); expect(f.request).not.toHaveBeenCalled();
  vi.stubGlobal("indexedDB", undefined);
  await expect(runAgent(f.options)).rejects.toThrow("未能保存");
  expect(network).not.toHaveBeenCalled();
});

it("recovers an explicit context overflow mid-task, keeps compactor JSON out of streaming and never repeats a write", async () => {
  const f = await setup();
  f.request.mockResolvedValue({ id: 80, name: "仅创建一次", currentUserRole: "OWNER", rowVersion: 0 });
  let normalCalls = 0, summaries = 0;
  const requests: unknown[] = [];
  const network = vi.fn<typeof fetch>(async (_url, init) => {
    const body = JSON.parse(String(init?.body));
    requests.push(body.messages);
    if (body.messages[0].content.startsWith("你是任务工作记忆整理器")) {
      summaries++; return response(JSON.stringify({ summary: "空间已创建，ID=80。不要再次创建，直接报告结果。" }));
    }
    if (++normalCalls === 1) return response({ name: "create_workspace", args: { name: "仅创建一次", description: "" } });
    if (normalCalls === 2) return new Response(JSON.stringify({ error: { code: "context_length_exceeded", message: "maximum context length exceeded" } }), { status: 400, headers: { "Content-Type": "application/json" } });
    return response("空间已创建一次，ID=80。");
  });
  vi.stubGlobal("fetch", network);
  let result;
  try { result = await runAgent({ ...f.options, extensions: { skills: false } }); }
  catch (error) { throw new Error(JSON.stringify({ error: String(error), normalCalls, summaries, notices: f.events.filter(e => e.type === "notice") })); }
  expect(result.status).toBe("completed");
  expect(summaries).toBeGreaterThan(0); expect(normalCalls).toBe(3);
  expect(f.request).toHaveBeenCalledTimes(1);
  expect(JSON.stringify(requests.at(-1))).toContain("ID=80");
  expect(f.events.filter(e => e.type === "text").map(e => e.text).join("")).toBe("空间已创建一次，ID=80。");
  const journal = (await f.store.turns(11, f.target.id))[0];
  expect(journal.messages.filter(m => m.role === "tool" && m.name === "create_workspace")).toHaveLength(1);
});
