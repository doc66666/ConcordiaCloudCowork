import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { AIMessage, HumanMessage, ToolMessage } from "@langchain/core/messages";
import { AgentHistoryStore } from "./history";
import { installHistoryBrowser } from "./history.testSupport";
import { runAgent, type AgentEvent } from "./runtime";
import { ReasoningTransport, type ThinkingOptions } from "./reasoning";
import { TaskContext } from "./context";

beforeEach(installHistoryBrowser);
afterEach(() => vi.unstubAllGlobals());

function stream(chunks: object[]) {
  const encoded = new TextEncoder().encode(chunks.map(c => "data: " + JSON.stringify(c) + "\r\n\r\n").join("") + "data: [DONE]\r\n\r\n");
  return new Response(new ReadableStream({
    start(controller) {
      // Split inside both multibyte characters and SSE records.
      for (let i = 0; i < encoded.length; i += 17) controller.enqueue(encoded.slice(i, i + 17));
      controller.close();
    },
  }), { headers: { "Content-Type": "text/event-stream" } });
}
function chat(...deltas: object[]) {
  const id = crypto.randomUUID();
  return stream(deltas.map((delta, i) => ({ id, model: "test", object: "chat.completion.chunk",
    choices: [{ index: 0, delta: i === 0 ? { role: "assistant", ...delta } : delta, finish_reason: null }] })));
}
const call = { tool_calls: [{ index: 0, id: "call-a", type: "function", function: { name: "current_user", arguments: "{}" } }] };
async function setup(overrides: ThinkingOptions = {}) {
  const store = new AgentHistoryStore(crypto.randomUUID()), session = await store.create(11, 2);
  const events: AgentEvent[] = [], controller = new AbortController();
  const options = { config: { baseUrl: "https://compatible.test/v1", model: "test", apiKey: "test-only", thinking: true, ...overrides },
    context: { user: { id: 11, email: "qa@example.test", displayName: "小明" }, workspace: { id: 2, name: "测试" } },
    prompt: "查询身份", client: { currentUserId: () => "11", request: vi.fn() },
    memory: { sessionId: session.id, allowedSessionIds: [] as string[], store }, signal: controller.signal,
    onEvent: (event: AgentEvent) => events.push(event) };
  const network = vi.fn<typeof fetch>(); vi.stubGlobal("fetch", network);
  const body = (i: number) => JSON.parse(String(network.mock.calls[i][1]?.body));
  const thinking = () => events.filter(e => e.type === "thinking").map(e => e.text).join("");
  return { options, store, session, network, events, body, thinking, controller };
}

it.each([
  ["https://compatible.test/v1", { reasoning_effort: "medium" }, { reasoning_effort: "none" }],
  ["https://api.deepseek.com/v1", { thinking: { type: "enabled" } }, { thinking: { type: "disabled" } }],
  ["https://dashscope-intl.aliyuncs.com/compatible-mode/v1", { enable_thinking: true }, { enable_thinking: false }],
  ["https://openrouter.ai/api/v1", { reasoning: { enabled: true } }, { reasoning: { enabled: false } }],
] as const)("sends the selected on/off parameters to %s", async (base, on, off) => {
  const { network, body } = await setup();
  for (const thinking of [true, false]) {
    network.mockResolvedValueOnce(chat({ content: "ok" }));
    const transport = new ReasoningTransport(base, { thinking }, vi.fn(), vi.fn(), vi.fn());
    await (await transport.fetch(base, { body: '{"messages":[]}' })).text();
  }
  expect(body(0)).toEqual({ messages: [], ...on });
  expect(body(1)).toEqual({ messages: [], ...off });
});

it("shows a single visible stream, returns tool results immediately and isolates replay from compression and references", async () => {
  const f = await setup({ thinkingProtocol: "thinking" });
  f.network.mockResolvedValueOnce(chat({ reasoning_content: "展示甲" }, { reasoning_content: "乙" }, call))
    .mockResolvedValueOnce(chat({ reasoning_content: "展示丙" }, { content: "完成。" }))
    .mockResolvedValueOnce(chat({ reasoning_content: "整理过程" }, { content: '{"summary":"查过身份","references":[]}' }))
    .mockResolvedValueOnce(chat({ content: "后续回答" }));
  expect((await runAgent(f.options)).text).toBe("完成。");
  expect(f.thinking()).toBe("展示甲乙\n\n展示丙");
  expect(f.events.find(e => e.type === "tool" && e.phase === "end")).toMatchObject({ result: expect.stringContaining("小明") });
  expect(f.body(1).messages.find((m: { role: string }) => m.role === "assistant").reasoning_content).toBe("展示甲乙");
  expect((await f.store.conversation(11, f.session.id))[0].displayThinking).toBe(f.thinking());
  expect(JSON.stringify(await f.store.turns(11, f.session.id))).not.toContain("展示");
  await runAgent({ ...f.options, memory: { ...f.options.memory, compact: true }, prompt: "继续" });
  expect(f.body(2).thinking.type).toBe("disabled");
  expect(f.body(3).thinking.type).toBe("enabled");
  expect(JSON.stringify([f.body(2), f.body(3)])).not.toMatch(/展示|整理过程|reasoning_content/);
  expect(f.thinking()).not.toContain("整理过程");
  expect((await f.store.get(11, f.session.id)).summary).toBe("查过身份");
  const target = await f.store.create(11, 2);
  const source = (await f.store.turns(11, f.session.id))[0];
  const read = { name: "read_session_history", arguments: JSON.stringify({ sessionId: f.session.id, cursor: null, limit: 5 }) };
  const select = { name: "select_session_context", arguments: JSON.stringify({ sessionId: f.session.id, messageIds: [source.messages[0].id], reason: "参考" }) };
  for (const fn of [read, select]) f.network.mockResolvedValueOnce(chat({ tool_calls: [{ index: 0, id: fn.name, type: "function", function: fn }] }));
  f.network.mockResolvedValueOnce(chat({ content: "已选" }));
  await runAgent({ ...f.options, memory: { store: f.store, sessionId: target.id, allowedSessionIds: [f.session.id] } });
  const refs = (await f.store.get(11, target.id)).references;
  expect(refs).toHaveLength(1);
  expect(JSON.stringify([refs, f.body(5), f.body(6)])).not.toMatch(/展示|displayThinking/);
  await f.store.remove(11, f.session.id);
  await expect(f.store.conversation(11, f.session.id)).rejects.toThrow();
});

it("does not expose encrypted or duplicate gateway detail fields, but forwards the intact tool continuation", async () => {
  const f = await setup();
  f.network.mockResolvedValueOnce(chat({ reasoning: "解析", reasoning_details: [
    { type: "reasoning.text", index: 0, text: "解析" }, { type: "reasoning.encrypted", index: 1, data: "OPAQUE" }] },
  { reasoning_details: [{ type: "reasoning.text", index: 0, text: "完毕", signature: "SIGNATURE" }] }, call))
    .mockResolvedValueOnce(chat({ content: "答复" }));
  expect((await runAgent(f.options)).text).toBe("答复");
  expect(f.thinking()).toBe("解析完毕");
  expect(f.body(1).messages.find((m: { role: string }) => m.role === "assistant").reasoning_details).toEqual([
    { type: "reasoning.text", index: 0, text: "解析完毕", signature: "SIGNATURE" },
    { type: "reasoning.encrypted", index: 1, data: "OPAQUE" },
  ]);
  expect(JSON.stringify([f.events, await f.store.conversation(11, f.session.id)])).not.toMatch(/OPAQUE|SIGNATURE/);
});

it.each([true, false])("splits tagged output, including a split closing tag and ordinary code (enabled=%s)", async thinking => {
  const f = await setup({ thinking });
  f.network.mockResolvedValueOnce(chat({ content: " <th" }, { content: "ink>思" }, { content: "考</thi" }, { content: "nk>示例 <think>" }));
  expect((await runAgent(f.options)).text).toBe("示例 <think>");
  expect(f.thinking()).toBe(thinking ? "思考" : "");
  expect(JSON.stringify(await f.store.turns(11, f.session.id))).not.toContain("思考");
});

it("degrades only once on rejected parameters, without repeating a tool, and supports empty reasoning", async () => {
  const f = await setup();
  f.network.mockResolvedValueOnce(new Response(JSON.stringify({ error: { param: "reasoning_effort", code: "unsupported_parameter" } }), { status: 400 }))
    .mockResolvedValueOnce(chat(call)).mockResolvedValueOnce(chat({ content: "回答" }));
  expect((await runAgent(f.options)).text).toBe("回答");
  expect(f.body(0).reasoning_effort).toBe("medium");
  expect(f.body(1).reasoning_effort).toBeUndefined();
  expect(f.body(2).reasoning_effort).toBeUndefined();
  expect(f.events.filter(e => e.type === "tool" && e.phase === "start")).toHaveLength(1);
  expect(f.events.some(e => e.type === "notice" && e.message.includes("默认模式"))).toBe(true);
  expect((await f.store.conversation(11, f.session.id))[0].displayThinking).toBe("");
});

it("keeps public Responses summaries out of the answer and handles stateless encrypted tool replay", async () => {
  const f = await setup({ thinkingProtocol: "responses" });
  const reasoning = { id: "rs_1", type: "reasoning", summary: [{ type: "summary_text", text: "公开摘要" }], encrypted_content: "OPAQUE" };
  const tool = { type: "function_call", id: "fc_1", call_id: "call_1", name: "current_user", arguments: "{}" };
  const response = { id: "resp_1", model: "test", object: "response", status: "completed", output: [reasoning, tool] };
  f.network.mockResolvedValueOnce(stream([
    { type: "response.created", response: { ...response, status: "in_progress", output: [] } },
    { type: "response.output_item.added", item: { type: "reasoning", id: "rs_1", summary: [] }, output_index: 0 },
    { type: "response.reasoning_summary_text.delta", item_id: "rs_1", summary_index: 0, delta: "公开摘要" },
    { type: "response.reasoning_summary_text.done", item_id: "rs_1", summary_index: 0, text: "公开摘要" },
    { type: "response.output_item.done", item: reasoning, output_index: 0 },
    { type: "response.output_item.added", item: tool, output_index: 1 },
    { type: "response.completed", response },
  ])).mockResolvedValueOnce(stream([
    { type: "response.created", response: { ...response, id: "resp_2", output: [] } },
    { type: "response.reasoning_summary_text.delta", item_id: "rs_2", summary_index: 0, delta: "继续" },
    { type: "response.output_text.delta", content_index: 0, delta: "最终答案" },
    { type: "response.completed", response: { ...response, id: "resp_2", output: [{ type: "message", role: "assistant",
      content: [{ type: "output_text", text: "最终答案", annotations: [] }] }] } },
  ]));
  expect((await runAgent(f.options)).text).toBe("最终答案");
  expect(String(f.network.mock.calls[0][0])).toMatch(/\/responses$/);
  expect(f.body(0)).toMatchObject({ reasoning: { effort: "medium", summary: "auto" }, store: false });
  expect(f.body(1).input).toContainEqual(expect.objectContaining({ type: "reasoning", encrypted_content: "OPAQUE" }));
  expect(f.body(1).input).toContainEqual(expect.objectContaining({ type: "function_call_output", call_id: "call_1" }));
  expect(f.thinking()).toBe("公开摘要\n\n继续");
  const turns = await f.store.turns(11, f.session.id);
  expect(turns[0].messages.at(-1)?.content).toBe("最终答案");
  expect(JSON.stringify([turns, f.events])).not.toContain("OPAQUE");
  expect(JSON.stringify(turns)).not.toContain("公开摘要");
});

it("pairs reused tool IDs by exchange, even after a prefix is compacted", async () => {
  const f = await setup();
  const wire = new ReasoningTransport(f.options.config.baseUrl, f.options.config, vi.fn(), vi.fn(), vi.fn());
  const assistant = new AIMessage({ content: "", tool_calls: [{ id: "id", name: "current_user", args: {} }] });
  const make = (n: number) => ({ body: JSON.stringify({ messages: Array(n).fill({ role: "assistant", tool_calls: [{ id: "id" }] }) }) });
  for (const [i, text] of ["FIRST", "SECOND"].entries()) {
    f.network.mockResolvedValueOnce(chat({ reasoning_content: text }));
    await (await wire.fetch("https://compatible.test", make(i))).text();
    wire.remember([assistant]);
  }
  expect(wire.extraTokens([assistant, assistant])).toBeGreaterThan(wire.extraTokens([assistant]));
  f.network.mockResolvedValueOnce(chat({ content: "ok" })).mockResolvedValueOnce(chat({ content: "ok" }));
  await (await wire.fetch("https://compatible.test", make(2))).text();
  expect(f.body(2).messages.map((m: { reasoning_content: string }) => m.reasoning_content)).toEqual(["FIRST", "SECOND"]);
  await (await wire.fetch("https://compatible.test", make(1))).text();
  expect(f.body(3).messages[0].reasoning_content).toBe("SECOND");
});

it.each(["eof", "length"])("does not execute even valid-looking tool arguments on %s truncation", async event => {
  const f = await setup();
  const chunk = { id: "aborted", choices: [{ index: 0, delta: { role: "assistant", ...call },
    finish_reason: event === "length" ? "length" : null }] };
  f.network.mockResolvedValueOnce(new Response("data: " + JSON.stringify(chunk) + "\n\n", { headers: { "Content-Type": "text/event-stream" } }));
  await expect(runAgent(f.options)).rejects.toThrow("截断");
  expect(f.network).toHaveBeenCalledTimes(1);
  expect(f.events.some(e => e.type === "tool")).toBe(false);
  expect((await f.store.turns(11, f.session.id))[0].status).toBe("failed");
});

it("stops during thinking and never promotes it to a partial answer", async () => {
  const f = await setup();
  f.network.mockResolvedValueOnce(chat({ reasoning_content: "分析片段" }, call));
  const result = await runAgent({ ...f.options, onEvent: event => {
    f.events.push(event);
    if (event.type === "thinking") f.controller.abort();
  } });
  expect(result).toEqual({ status: "cancelled", text: "" });
  expect(f.events.some(e => e.type === "tool")).toBe(false);
  expect(JSON.stringify(await f.store.turns(11, f.session.id))).not.toContain("分析片段");
  expect((await f.store.conversation(11, f.session.id))[0].displayThinking).toBe("分析片段");
});

it("excludes every assistant reasoning carrier from working compaction while retaining tool receipts", async () => {
  const invoke = vi.fn(async () => new AIMessage('{"summary":"已创建"}'));
  const ctx = new TaskContext({ model: { invoke }, guard: vi.fn(), signal: new AbortController().signal, notice: vi.fn(), project: m => m });
  const assistant = new AIMessage({ content: [{ type: "reasoning", reasoning: "SECRET-A" }, { type: "text", text: "开始" }],
    tool_calls: [{ id: "a", name: "create_workspace", args: { name: "项目" } }],
    response_metadata: { output: [{ type: "reasoning", encrypted_content: "SECRET-B" }] }, additional_kwargs: { reasoning_content: "SECRET-C" } });
  await ctx.prepare([new HumanMessage("创建"), assistant,
    new ToolMessage({ name: "create_workspace", tool_call_id: "a", content: '{"created":true,"id":89}' })], "", true);
  const data = JSON.stringify(invoke.mock.calls);
  expect(data).not.toContain("SECRET");
  for (const value of ["开始", "create_workspace", "created", "89"]) expect(data).toContain(value);
});
