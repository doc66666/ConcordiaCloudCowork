import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "../api";
import type { DocumentNode } from "../types";
import { providerUrl, readTools, runAgent, type AgentContext, type AgentEvent, type BusinessClient } from "./runtime";

const context: AgentContext = {
  user: { id: 17, email: "alice@example.test", displayName: "Alice" },
  workspace: { id: 23, name: "Project" },
};

function setup(selectedContext = context) {
  const controller = new AbortController();
  const request = vi.fn<BusinessClient["request"]>().mockResolvedValue([]);
  const currentUserId = vi.fn<BusinessClient["currentUserId"]>().mockReturnValue("17");
  const client: BusinessClient = {
    request: <T>(...args: Parameters<BusinessClient["request"]>) => request(...args) as Promise<T>, currentUserId,
  };
  const emit = vi.fn<(event: AgentEvent) => void>();
  const tools = readTools(selectedContext, controller.signal, emit, client);
  const currentUser = tools.find(t => t.name === "current_user")!;
  const listNodes = tools.find(t => t.name === "list_nodes")!;
  return { controller, request, currentUserId, client, emit, tools, currentUser, listNodes };
}

afterEach(() => vi.unstubAllGlobals());

describe("model endpoint validation", () => {
  it.each([
    [" https://provider.example/v1/ ", "https://provider.example/v1"],
    ["http://localhost:1234/v1", "http://localhost:1234/v1"],
    ["http://127.0.0.1:1234/v1", "http://127.0.0.1:1234/v1"],
    ["http://[::1]:1234/v1", "http://[::1]:1234/v1"],
  ])("normalizes the permitted endpoint %s", (input, expected) => {
    expect(providerUrl(input)).toBe(expected);
  });

  it.each([
    "not-a-url", "http://provider.example/v1", "https://user:password@provider.example/v1",
    "https://provider.example/v1?token=private", "https://provider.example/v1#fragment",
    "file:///private/model", "javascript:alert(1)", "http://localhost.example/v1",
  ])("rejects insecure or credential-bearing endpoints: %s", input => {
    expect(() => providerUrl(input)).toThrow();
  });
});

describe("read-only agent tools", () => {
  it("exposes only metadata tools and gets identity from the signed-in application", async () => {
    const { tools, currentUser, listNodes, request } = setup();
    expect(tools.map(t => t.name)).toEqual(["current_user", "list_nodes"]);
    const result = await currentUser.invoke({});
    expect(JSON.parse(result)).toEqual({ userId: 17, displayName: "Alice", workspace: { id: 23, name: "Project" } });
    expect(result).not.toContain(context.user.email);
    expect(request).not.toHaveBeenCalled();
    // A model cannot change the user or workspace through tool arguments.
    // @ts-expect-error Models supply untrusted JSON; verify runtime schema enforcement too.
    await expect(currentUser.invoke({ userId: 99 })).rejects.toThrow();
    await expect(listNodes.invoke({ parentId: null, afterId: 0, workspaceId: 99 })).rejects.toThrow();
    expect(request).not.toHaveBeenCalled();
  });

  it("uses the selected workspace, forwards cancellation, and strips nonessential fields", async () => {
    const { listNodes, controller, request, emit } = setup();
    const node: DocumentNode = { id: 45, workspaceId: 23, parentId: 9, name: "x".repeat(300), type: "DOCUMENT",
      path: "/private/path", rowVersion: 2, createdAt: "2026-10-28", updatedAt: "2026-10-28", createdBy: 17 };
    request.mockResolvedValue([node]);
    const result = JSON.parse(await listNodes.invoke({ parentId: 9, afterId: 12 }));
    expect(request).toHaveBeenCalledExactlyOnceWith("/workspaces/23/nodes?limit=20&afterId=12&parentId=9", { signal: controller.signal });
    expect(result).toEqual({ items: [{ id: 45, name: "x".repeat(255), type: "DOCUMENT", rowVersion: 2 }], more: false, nextAfterId: 45 });
    expect(emit.mock.calls.map(([event]) => event)).toEqual([
      { type: "tool", name: "list_nodes", phase: "start" },
      { type: "tool", name: "list_nodes", phase: "end", detail: "完成" },
    ]);
    // No method/body/credential override: the existing business client's GET and identity are reused.
    expect(Object.keys(request.mock.calls[0][1]!)).toEqual(["signal"]);
  });

  it("paginates root metadata without allowing arbitrary request paths or invalid IDs", async () => {
    const { listNodes, request } = setup();
    request.mockResolvedValue(Array.from({ length: 20 }, (_, i) => ({ id: i + 1, name: `node-${i}`, type: "FILE", rowVersion: 1 })));
    const result = JSON.parse(await listNodes.invoke({ parentId: null, afterId: 0 }));
    expect(request.mock.calls[0][0]).toBe("/workspaces/23/nodes?limit=20&afterId=0");
    expect(result).toMatchObject({ more: true, nextAfterId: 20 });
    expect(result.items).toHaveLength(20);
    for (const args of [{ parentId: -1, afterId: 0 }, { parentId: null, afterId: -1 },
      { parentId: 0.1, afterId: 0 }, { parentId: null, afterId: Number.MAX_SAFE_INTEGER + 1 },
      { parentId: null, afterId: 0, path: "/users" }]) {
      await expect(listNodes.invoke(args)).rejects.toThrow();
    }
    expect(request).toHaveBeenCalledTimes(1);
  });

  it("does not query a default or arbitrary workspace when none is selected", async () => {
    const { listNodes, request } = setup({ ...context, workspace: null });
    expect(JSON.parse(await listNodes.invoke({ parentId: null, afterId: 0 }))).toMatchObject({ error: "NO_WORKSPACE" });
    expect(request).not.toHaveBeenCalled();
  });

  it.each([
    [new ApiError("FORBIDDEN", 403, "private backend details and credentials"), "FORBIDDEN"],
    [new Error("private transport details and credentials"), "READ_FAILED"],
  ])("returns bounded safe feedback on permission/transport failure", async (failure, expectedCode) => {
    const { listNodes, request, emit } = setup();
    request.mockRejectedValue(failure);
    const result = await listNodes.invoke({ parentId: null, afterId: 0 });
    expect(JSON.parse(result)).toEqual({ error: expectedCode, message: "读取失败；不要猜测内容或声称成功。" });
    expect(result).not.toContain("private");
    expect(emit).toHaveBeenLastCalledWith({ type: "tool", name: "list_nodes", phase: "end", detail: "读取失败" });
  });

  it("refuses a tool before requesting data after account switching or logout", async () => {
    const { listNodes, currentUserId, request, emit } = setup();
    currentUserId.mockReturnValue("18");
    await expect(listNodes.invoke({ parentId: null, afterId: 0 })).rejects.toThrow("登录身份已改变");
    expect(request).not.toHaveBeenCalled();
    expect(emit).not.toHaveBeenCalled();
  });

  it("discards an in-flight response if the logged-in identity changes", async () => {
    const { listNodes, currentUserId, request, emit } = setup();
    request.mockImplementation(async () => { currentUserId.mockReturnValue("18"); return []; });
    await expect(listNodes.invoke({ parentId: null, afterId: 0 })).rejects.toThrow("登录身份已改变");
    expect(emit).toHaveBeenCalledTimes(1);
    expect(emit).toHaveBeenCalledWith({ type: "tool", name: "list_nodes", phase: "start" });
  });

  it("does not start any tool action after cancellation", async () => {
    const { listNodes, currentUser, controller, request, emit } = setup();
    controller.abort();
    await expect(listNodes.invoke({ parentId: null, afterId: 0 })).rejects.toMatchObject({ name: "AbortError" });
    await expect(currentUser.invoke({})).rejects.toMatchObject({ name: "AbortError" });
    expect(request).not.toHaveBeenCalled();
    expect(emit).not.toHaveBeenCalled();
  });

  it("discards a response arriving after cancellation without publishing success", async () => {
    const { listNodes, controller, request, emit } = setup();
    request.mockImplementation(async () => { controller.abort(); return []; });
    await expect(listNodes.invoke({ parentId: null, afterId: 0 })).rejects.toMatchObject({ name: "AbortError" });
    expect(emit).toHaveBeenCalledTimes(1);
    expect(emit).toHaveBeenCalledWith({ type: "tool", name: "list_nodes", phase: "start" });
  });

  it("shares a six-call budget across tools without issuing a seventh request", async () => {
    const { currentUser, listNodes, request } = setup();
    await currentUser.invoke({});
    for (let i = 0; i < 5; i++) await listNodes.invoke({ parentId: null, afterId: 0 });
    await expect(listNodes.invoke({ parentId: null, afterId: 0 })).rejects.toThrow("工具调用上限");
    expect(request).toHaveBeenCalledTimes(5);
  });
});

describe("agent cancellation boundary", () => {
  it("returns cancelled before constructing a model or making network/tool calls", async () => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>().mockRejectedValue(new Error("Unexpected network request"));
    vi.stubGlobal("fetch", network);
    controller.abort();
    const result = await runAgent({ config: { baseUrl: "https://provider.example/v1", model: "test-model", apiKey: "unit-test-placeholder" },
      prompt: "List my files", context, signal: controller.signal, onEvent: emit, client });
    expect(result).toEqual({ status: "cancelled", text: "" });
    expect(network).not.toHaveBeenCalled();
    expect(request).not.toHaveBeenCalled();
    expect(emit).not.toHaveBeenCalled();
  });
});

describe("explicit LangGraph with a local fake SSE provider", () => {
  const config = { baseUrl: "https://provider.example/v1", model: "test-model", apiKey: "unit-test-placeholder" };
  function sse(deltas: Record<string, unknown>[]) {
    const id = crypto.randomUUID(); // Each completion must have a distinct message identity in LangGraph.
    const events = deltas.map(delta => `data: ${JSON.stringify({ id, object: "chat.completion.chunk",
      created: 0, model: "test-model", choices: [{ index: 0, delta, finish_reason: null }] })}\n\n`).join("");
    return new Response(`${events}data: [DONE]\n\n`, { headers: { "Content-Type": "text/event-stream" } });
  }

  function calls(items: { name: string; args: object; id?: string }[]) {
    return sse([{ role: "assistant", tool_calls: items.map((item, index) => ({ index,
      id: item.id ?? `call_${index}`, type: "function",
      function: { name: item.name, arguments: JSON.stringify(item.args) },
    })) }]);
  }

  it("routes a direct streamed answer to finish without executing tools", async () => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>().mockResolvedValueOnce(sse([{ role: "assistant", content: "你好" }, { content: "。" }]));
    vi.stubGlobal("fetch", network);
    expect(await runAgent({ config, prompt: "你好", context, signal: controller.signal, onEvent: emit, client }))
      .toEqual({ status: "completed", text: "你好。" });
    expect(network).toHaveBeenCalledTimes(1);
    expect(request).not.toHaveBeenCalled();
    expect(emit.mock.calls.map(([event]) => event)).toEqual([{ type: "text", text: "你好" }, { type: "text", text: "。" }]);
  });

  it.each([
    ["delete_workspace", {}, "UNKNOWN_TOOL"],
    ["list_nodes", { parentId: null, afterId: 0, userId: 999 }, "INVALID_TOOL_ARGUMENTS"],
  ])("returns a safe error for %s and allows the model to correct its next call", async (name, args, errorCode) => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(calls([{ name, args }]))
      .mockResolvedValueOnce(calls([{ name: "list_nodes", args: { parentId: null, afterId: 0 }, id: "corrected" }]))
      .mockResolvedValueOnce(sse([{ role: "assistant", content: "目录为空。" }]));
    vi.stubGlobal("fetch", network);
    const result = await runAgent({ config, prompt: "查看目录", context, signal: controller.signal, onEvent: emit, client });
    expect(result.text).toBe("目录为空。");
    expect(request).toHaveBeenCalledTimes(1);
    const secondBody = JSON.parse(String(network.mock.calls[1][1]?.body));
    expect(secondBody.messages).toContainEqual(expect.objectContaining({ role: "tool", tool_call_id: "call_0",
      content: expect.stringContaining(errorCode) }));
    expect(secondBody.parallel_tool_calls).toBe(false);
  });

  it("rejects a batch over the shared tool budget before its first mutation", async () => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>().mockResolvedValueOnce(calls([
      { name: "create_workspace", args: { name: "Must not exist", description: null } },
      ...Array.from({ length: 16 }, () => ({ name: "current_user", args: {} })),
    ]));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "创建空间", context, signal: controller.signal, onEvent: emit, client }))
      .rejects.toThrow("工具调用上限");
    expect(request).not.toHaveBeenCalled();
    expect(emit.mock.calls.some(([e]) => e.type === "tool")).toBe(false);
    expect(network).toHaveBeenCalledTimes(1);
  });

  it("counts unknown tool calls toward the limit instead of looping forever", async () => {
    const { controller, client, request, emit } = setup();
    let attempt = 0;
    const network = vi.fn<typeof fetch>().mockImplementation(async () =>
      calls([{ name: "unknown", args: {}, id: `unknown_${++attempt}` }]));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "查看目录", context, signal: controller.signal, onEvent: emit, client }))
      .rejects.toThrow("工具调用上限");
    expect(network).toHaveBeenCalledTimes(17);
    expect(request).not.toHaveBeenCalled();
  });

  it("allows a final model answer after exactly sixteen tool calls", async () => {
    const { controller, client, request, emit } = setup();
    let attempt = 0;
    const network = vi.fn<typeof fetch>().mockImplementation(async () => ++attempt <= 16
      ? calls([{ name: "list_nodes", args: { parentId: null, afterId: 0 }, id: `page_${attempt}` }])
      : sse([{ role: "assistant", content: "查询完成。" }]));
    vi.stubGlobal("fetch", network);
    expect(await runAgent({ config, prompt: "查看目录", context, signal: controller.signal, onEvent: emit, client }))
      .toEqual({ status: "completed", text: "查询完成。" });
    expect(request).toHaveBeenCalledTimes(16);
    expect(network).toHaveBeenCalledTimes(17);
  });

  it("rejects duplicate call IDs before the first business write", async () => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>().mockResolvedValueOnce(calls([
      { name: "create_workspace", args: { name: "Must not exist", description: null }, id: "same" },
      { name: "current_user", args: {}, id: "same" },
    ]));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "创建空间", context, signal: controller.signal, onEvent: emit, client }))
      .rejects.toThrow("编号缺失或重复");
    expect(request).not.toHaveBeenCalled();
  });

  it("does not treat malformed JSON tool arguments as a completed answer or execute its valid sibling", async () => {
    const { controller, client, request, emit } = setup();
    const network = vi.fn<typeof fetch>().mockResolvedValueOnce(sse([{ role: "assistant", tool_calls: [
      { index: 0, id: "create", type: "function", function: { name: "create_workspace", arguments: JSON.stringify({ name: "Must not exist", description: null }) } },
      { index: 1, id: "bad", type: "function", function: { name: "list_nodes", arguments: "{invalid" } },
    ] }]));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "创建空间", context, signal: controller.signal, onEvent: emit, client }))
      .rejects.toThrow("不是有效 JSON");
    expect(request).not.toHaveBeenCalled();
  });

  it("stops between graph tool steps when the signed-in identity changes", async () => {
    const { controller, client, currentUserId, request, emit } = setup();
    request.mockImplementation(async () => { currentUserId.mockReturnValue("99"); return []; });
    const network = vi.fn<typeof fetch>().mockResolvedValueOnce(calls([
      { name: "list_nodes", args: { parentId: null, afterId: 0 } },
      { name: "create_workspace", args: { name: "Must not exist", description: null } },
    ]));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "查看目录后创建空间", context, signal: controller.signal, onEvent: emit, client }))
      .rejects.toThrow("登录身份已改变");
    expect(request).toHaveBeenCalledTimes(1);
    expect(network).toHaveBeenCalledTimes(1);
  });

  it("executes a tool and sends its result back to the model without mixing tool JSON into the reply", async () => {
    const { controller, client, request, emit } = setup();
    request.mockResolvedValue([{ id: 45, name: "notes.md", type: "FILE", rowVersion: 2 }]);
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(sse([{ role: "assistant", tool_calls: [{ index: 0, id: "call_list", type: "function",
        function: { name: "list_nodes", arguments: JSON.stringify({ parentId: null, afterId: 0 }) } }] }]))
      .mockResolvedValueOnce(sse([{ role: "assistant", content: "找到 " }, { content: "notes.md。" }]));
    vi.stubGlobal("fetch", network);
    const result = await runAgent({ config, prompt: "List my files", context, signal: controller.signal, onEvent: emit, client });

    expect(result).toEqual({ status: "completed", text: "找到 notes.md。" });
    expect(emit.mock.calls.map(([event]) => event).filter(event => event.type === "text")).toEqual([
      { type: "text", text: "找到 " }, { type: "text", text: "notes.md。" },
    ]);
    expect(request).toHaveBeenCalledTimes(1);
    expect(network).toHaveBeenCalledTimes(2);
    const secondBody = JSON.parse(String(network.mock.calls[1][1]?.body));
    expect(secondBody.messages).toContainEqual(expect.objectContaining({ role: "tool", tool_call_id: "call_list",
      content: JSON.stringify({ items: [{ id: 45, name: "notes.md", type: "FILE", rowVersion: 2 }], more: false, nextAfterId: 45 }) }));
    for (const [, options] of network.mock.calls) {
      expect(options?.credentials).toBe("omit");
      expect(options?.redirect).toBe("error");
      expect(options?.signal).toBeDefined();
    }
  });

  it("propagates cancellation through LangChain and the OpenAI SDK to the pending fetch", async () => {
    const { controller, client, request, emit } = setup();
    let begin!: () => void;
    const started = new Promise<void>(resolve => { begin = resolve; });
    let providerSignal: AbortSignal | null | undefined;
    const network = vi.fn<typeof fetch>().mockImplementation((_input, options) => {
      providerSignal = options?.signal;
      begin();
      return new Promise<Response>((_resolve, reject) => providerSignal?.addEventListener("abort", () => {
        reject(new DOMException("Aborted", "AbortError"));
      }, { once: true }));
    });
    vi.stubGlobal("fetch", network);
    const pending = runAgent({ config, prompt: "List my files", context, signal: controller.signal, onEvent: emit, client });
    await started;
    expect(providerSignal?.aborted).toBe(false);
    controller.abort();
    expect(await pending).toEqual({ status: "cancelled", text: "" });
    expect(providerSignal?.aborted).toBe(true);
    expect(network).toHaveBeenCalledTimes(1);
    expect(request).not.toHaveBeenCalled();
    expect(emit).not.toHaveBeenCalled();
  });

  it("registers business tools and keeps subsequent operations scoped to the user-selected workspace", async () => {
    const { controller, client, request, emit } = setup();
    request.mockResolvedValueOnce({ id: 99, name: "New" }).mockResolvedValueOnce({ id: 50, workspaceId: 23, name: "Docs", type: "FOLDER", rowVersion: 0 });
    const call = (name: string, args: object) => sse([{ role: "assistant", tool_calls: [{ index: 0, id: "call_" + name, type: "function", function: { name, arguments: JSON.stringify(args) } }] }]);
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(call("create_workspace", { name: "New", description: null }))
      .mockResolvedValueOnce(call("create_folder", { name: "Docs", parentId: null }))
      .mockResolvedValueOnce(sse([{ role: "assistant", content: "已创建空间和文件夹。" }]));
    vi.stubGlobal("fetch", network);
    await runAgent({ config, prompt: "创建New空间及Docs文件夹", context, signal: controller.signal, onEvent: emit, client });
    expect(context.workspace?.id).toBe(23);
    expect(request.mock.calls.map(([path]) => path)).toEqual(["/workspaces", "/workspaces/23/nodes"]);
    const first = JSON.parse(String(network.mock.calls[0][1]?.body));
    expect(first.tools.map((t: { function: { name: string } }) => t.function.name)).toEqual(expect.arrayContaining([
      "create_workspace", "create_folder", "create_document", "invite_member", "rename_node", "move_node",
    ]));
    const second = JSON.parse(String(network.mock.calls[1][1]?.body));
    expect(second.messages.some((m: { role: string; content: string }) => m.role === "tool" && JSON.parse(m.content).id === 99)).toBe(true);
  });

  it("rejects overlapping file and business mutations even if the model emits parallel tool calls", async () => {
    const { controller, client, request, emit } = setup();
    request.mockImplementation(async () => { await new Promise(r => setTimeout(r, 30)); return { id: 99, name: "New" }; });
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(sse([{ role: "assistant", tool_calls: [
        { index: 0, id: "create", type: "function", function: { name: "create_workspace", arguments: JSON.stringify({ name: "New", description: null }) } },
        { index: 1, id: "open", type: "function", function: { name: "open_file_for_edit", arguments: JSON.stringify({ nodeId: 45 }) } },
      ] }]))
      .mockResolvedValueOnce(sse([{ role: "assistant", content: "仅创建完成。" }]));
    vi.stubGlobal("fetch", network);
    await runAgent({ config, prompt: "创建空间", context, signal: controller.signal, onEvent: emit, client });
    expect(request).toHaveBeenCalledTimes(1);
    expect(String(network.mock.calls[1][1]?.body)).toContain("TOOL_BUSY");
  });

  it.each(["replace_file_text", "write_file"])("runs the model-driven %s edit and releases its lock without exposing it to the model", async editTool => {
    const { controller, client, request, emit } = setup();
    const node = { id: 45, name: "notes.md", type: "FILE", rowVersion: 2 };
    const privateToken = "11111111-2222-4333-8444-555555555555";
    request.mockImplementation(async <T>(path: string, options: RequestInit = {}) => {
      if (path.endsWith("/read/nodes")) return [node] as T;
      if (path.includes("edit-lease")) return (options.method === "DELETE" ? true : {
        token: privateToken, expiresAt: new Date(Date.now() + 30000).toISOString(), mode: "AGENT",
      }) as T;
      if (path.includes("/content?")) return (options.method === "PUT" ? { ...node, rowVersion: 3 } : new Blob(["# Before\n"])) as T;
      return node as T;
    });
    const call = (name: string, args: object) => sse([{ role: "assistant", tool_calls: [{ index: 0, id: "call_" + name, type: "function",
      function: { name, arguments: JSON.stringify(args) } }] }]);
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(call("open_file_for_edit", { nodeId: 45 }))
      .mockResolvedValueOnce(call(editTool, editTool === "write_file" ? { content: "# After\n" } : { oldText: "Before", newText: "After" }))
      .mockResolvedValueOnce(call("save_file", {}))
      .mockResolvedValueOnce(sse([{ role: "assistant", content: "已保存。" }]));
    vi.stubGlobal("fetch", network);
    expect(await runAgent({ config, prompt: "把notes.md标题改为After并保存", context, signal: controller.signal, onEvent: emit, client }))
      .toEqual({ status: "completed", text: "已保存。" });
    expect(network).toHaveBeenCalledTimes(4);
    for (const [, options] of network.mock.calls) expect(String(options?.body)).not.toContain(privateToken);
    const upload = request.mock.calls.find(([path, options]) => path.includes("/content?") && options?.method === "PUT")!;
    expect(await ((upload[1]?.body as FormData).get("file") as File).text()).toBe("# After\n");
    expect(upload[0]).toContain("rowVersion=2&leaseToken=" + privateToken);
    expect(request.mock.calls.at(-1)?.[1]?.method).toBe("DELETE");
    expect(request.mock.calls.at(-1)?.[1]?.signal?.aborted).toBe(false);
    expect(emit).toHaveBeenCalledWith({ type: "file-saved", node: { ...node, rowVersion: 3 } });
  });

  it("halts the entire agent after an ambiguous file save and explains the real cause", async () => {
    const { controller, client, request, emit } = setup();
    request.mockImplementation(async <T>(path: string, options: RequestInit = {}) => {
      if (path.endsWith("/read/nodes")) return [{ id: 45, workspaceId: 23, name: "notes.md", type: "FILE", rowVersion: 2 }] as T;
      if (path.includes("edit-lease")) return (options.method === "DELETE" ? true : { token: crypto.randomUUID(), expiresAt: new Date(Date.now() + 30000).toISOString(), mode: "AGENT" }) as T;
      if (path.includes("/content?")) {
        if (options.method === "PUT") throw new Error("lost upload reply");
        return new Blob(["old"]) as T;
      }
      return { id: 45, workspaceId: 23, name: "notes.md", type: "FILE", rowVersion: 2 } as T;
    });
    const call = (name: string, args: object) => sse([{ role: "assistant", tool_calls: [{ index: 0, id: "call_" + name, type: "function", function: { name, arguments: JSON.stringify(args) } }] }]);
    const network = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(call("open_file_for_edit", { nodeId: 45 }))
      .mockResolvedValueOnce(call("write_file", { content: "new complete document" }))
      .mockResolvedValueOnce(call("save_file", {}))
      .mockResolvedValueOnce(call("create_workspace", { name: "must-not-run", description: null }));
    vi.stubGlobal("fetch", network);
    await expect(runAgent({ config, prompt: "改写并保存", context, signal: controller.signal, onEvent: emit, client })).rejects.toThrow("文件保存结果不确定");
    expect(network).toHaveBeenCalledTimes(3);
    expect(request.mock.calls.some(([path]) => path === "/workspaces")).toBe(false);
    expect(request.mock.calls.at(-1)![1]!.method).toBe("DELETE");
    expect(emit).toHaveBeenCalledWith(expect.objectContaining({ type: "draft", state: "uncertain", text: "new complete document" }));
  });
});
