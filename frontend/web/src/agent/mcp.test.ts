import { afterEach, expect, it, vi } from "vitest";
import { discoverMcpTools, mcpEndpoint, mcpTools } from "./mcp";
import type { AgentEvent } from "./runtime";

const definition = { name: "notes.lookup.v2", description: "Read a note", inputSchema: {
  type: "object", properties: { id: { type: "integer" } }, required: ["id"], additionalProperties: false,
} };
function fixture({ result = { content: [{ type: "text", text: "note content" }] } as object, fail = false } = {}) {
  const requests: { body: any; init: RequestInit }[] = [];
  const network = vi.fn<typeof fetch>(async (_input, init) => {
    const body = init?.body ? JSON.parse(String(init.body)) : null; requests.push({ body, init: init ?? {} });
    if (init?.method === "GET") return new Response(null, { status: 405 });
    if (body?.id == null) return new Response(null, { status: 202 });
    if (fail && body.method === "tools/call") throw new Error("private upstream error");
    const response = body.method === "initialize" ? { protocolVersion: "2025-11-25", serverInfo: { name: "fixture", version: "1" }, capabilities: { tools: {} } }
      : body.method === "tools/list" ? { tools: Array.from({ length: 120 }, (_, i) => ({ ...definition, name: i === 0 ? definition.name : `helper.${i}` })) } : result;
    return new Response(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: response }), { headers: { "Content-Type": "application/json" } });
  });
  vi.stubGlobal("fetch", network); return { network, requests };
}
afterEach(() => vi.unstubAllGlobals());
const config = { id: "notes", endpoint: "http://127.0.0.1:4318/mcp", token: "fixture-mcp-only-token", headers: { "X-Test-Key": "custom-test-credential" } };
async function setup(fixtureOptions = {}) {
  const f = fixture(fixtureOptions), controller = new AbortController(), events: AgentEvent[] = [];
  const bound = await mcpTools(config, controller.signal, () => controller.signal.throwIfAborted(), event => events.push(event));
  const invoke = (name: string, args: any) => bound.tools.find(t => t.name === name)!.invoke(args);
  return { ...f, bound, invoke, controller, events };
}
it("discovers more than 100 tools without name rewriting and sends only configured credentials", async () => {
  const f = fixture(); const result = await discoverMcpTools(config, new AbortController().signal);
  expect(result.tools).toHaveLength(120); expect(result.tools[0].name).toBe(definition.name);
  expect(f.requests.some(r => r.body?.method === "tools/call")).toBe(false);
  for (const request of f.requests) {
    expect(new Headers(request.init.headers).get("Authorization")).toBe(`Bearer ${config.token}`);
    expect(new Headers(request.init.headers).get("X-Test-Key")).toBe("custom-test-credential");
    expect(request.init.credentials).toBe("omit"); expect(request.init.redirect).toBe("error");
  }
});
it("lazily lists schemas and validates arguments before sending a dotted-name tool call", async () => {
  const f = await setup();
  try {
    expect(f.requests).toHaveLength(0);
    const listing = JSON.parse(await f.invoke("list_mcp_tools", { serverId: "notes", query: "notes.lookup", offset: 0, limit: 20 }));
    expect(JSON.parse(listing.data).tools[0].inputSchema).toEqual(definition.inputSchema);
    const wrong = JSON.parse(await f.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{"id":"bad"}' }));
    expect(wrong.error).toBe("INVALID_TOOL_ARGUMENTS");
    expect(f.requests.some(r => r.body?.method === "tools/call")).toBe(false);
    const good = JSON.parse(await f.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{"id":1}' }));
    expect(JSON.parse(good.data).content[0].text).toBe("note content");
  } finally { await f.bound.close(); }
});
it("retains large results for paging without a second side effect and redacts echoed credentials", async () => {
  const f = await setup({ result: { content: [{ type: "text", text: config.token + "x".repeat(20000) }] } });
  try {
    const first = JSON.parse(await f.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{"id":1}' }));
    expect(first.nextOffset).toBe(16000); expect(first.data).not.toContain(config.token);
    const second = JSON.parse(await f.invoke("read_mcp_result", { resultId: first.resultId, offset: first.nextOffset }));
    expect(second.nextOffset).toBeNull(); expect(JSON.parse(first.data + second.data).content[0].text).toBe('[已隐藏凭据]' + 'x'.repeat(20000));
    expect(f.requests.filter(r => r.body?.method === "tools/call")).toHaveLength(1);
  } finally { await f.bound.close(); }
});
it("returns explicit business errors but stops on ambiguous transport failure without retrying", async () => {
  const f = await setup({ result: { isError: true, content: [{ type: "text", text: "Unsupported identifier" }] } });
  try { expect(JSON.parse(JSON.parse(await f.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{"id":1}' })).data).isError).toBe(true); }
  finally { await f.bound.close(); }
  const g = await setup({ fail: true });
  try {
    await expect(g.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{"id":1}' })).rejects.toThrow("无法确认");
    expect(g.requests.filter(r => r.body?.method === "tools/call")).toHaveLength(1);
  } finally { await g.bound.close(); }
});
it("does not connect or execute after cancellation", async () => {
  const f = await setup(); f.controller.abort();
  await expect(f.invoke("call_mcp_tool", { serverId: "notes", name: definition.name, argumentsJson: '{}' })).rejects.toThrow();
  expect(f.requests).toHaveLength(0); await f.bound.close();
});
it("accepts LAN HTTP and query endpoints while rejecting non-HTTP schemes and userinfo", () => {
  expect(mcpEndpoint("http://192.168.1.2:1234/mcp?mode=test")).toContain("mode=test");
  for (const value of ["file:///mcp", "https://user:secret@example.test/mcp", "javascript:alert(1)"]) expect(() => mcpEndpoint(value)).toThrow();
});
