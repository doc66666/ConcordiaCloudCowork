// @vitest-environment jsdom
import { useState } from "react";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import AgentExtensions, { parseMcpConfig } from "./AgentExtensions";
import { discoverMcpTools } from "./mcp";
import { installHistoryBrowser } from "./history.testSupport";
import type { AgentExtensions as Options } from "./runtime";
import { WEB_SEARCH_SERVER } from "./webSearch";
vi.mock("./mcp", () => ({ discoverMcpTools: vi.fn() }));
beforeEach(installHistoryBrowser);
afterEach(() => { cleanup(); vi.resetAllMocks(); vi.unstubAllGlobals(); });
function Harness({ change = (_value: Options) => {} }: { change?: (value: Options) => void }) {
  const [value, setValue] = useState<Options>({ skills: true });
  return <AgentExtensions value={value} onChange={next => { setValue(next); change(next); }} busy={false} onDiscovering={() => {}} ownerId={11} />;
}
async function add(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByText("扩展能力")); await user.click(screen.getByText("添加 HTTP / SSE 服务"));
  await user.type(screen.getByLabelText("MCP 服务地址"), "http://localhost:4318/mcp");
  await user.type(screen.getByLabelText("MCP Token"), "fixture-secret");
  await user.click(screen.getByRole("button", { name: "连接并接入服务" }));
}
it("enables the server's full dynamic catalog and allows removal", async () => {
  vi.mocked(discoverMcpTools).mockResolvedValue({ tools: [], skipped: 0 });
  const change = vi.fn(), user = userEvent.setup(); render(<Harness change={change} />); await add(user);
  await screen.findByText(/发现 0 个工具/);
  expect(change.mock.lastCall![0].servers).toHaveLength(1);
  expect(change.mock.lastCall![0].servers[0].tools).toBeUndefined();
  await user.click(screen.getByRole("button", { name: "移除服务" })); expect(change.mock.lastCall![0].servers).toEqual([]);
});
it("aborts discovery on unmount", async () => {
  let signal!: AbortSignal;
  vi.mocked(discoverMcpTools).mockImplementation((_config, supplied) => { signal = supplied;
    return new Promise((_resolve, reject) => supplied.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")), { once: true })); });
  const user = userEvent.setup(), view = render(<Harness />); await add(user); await waitFor(() => expect(signal).toBeDefined());
  view.unmount(); expect(signal.aborted).toBe(true);
});
it("imports multiple common JSON server configurations and directs stdio to the bridge", () => {
  expect(parseMcpConfig(JSON.stringify({ mcpServers: { alpha: { url: "https://a.test/mcp" }, beta: { url: "https://b.test/sse", type: "sse", headers: { "x-api-key": "test" } } } }))).toHaveLength(2);
  expect(() => parseMcpConfig('{"mcpServers":{"fs":{"command":"npx"}}}')).toThrow("桥接");
});

it("adds provider-independent search only after discovery and forwards no project/model credentials", async () => {
  vi.mocked(discoverMcpTools).mockResolvedValue({ tools: [{ name: "web_search_exa", description: "search", inputSchema: { type: "object" }, signature: "test" }], skipped: 0 });
  const change = vi.fn(), user = userEvent.setup(); render(<Harness change={change} />);
  await user.click(screen.getByText("扩展能力"));
  await user.click(screen.getByRole("button", { name: "接入联网搜索（Exa）" }));
  await screen.findByRole("button", { name: "联网搜索已接入" });
  expect(change.mock.lastCall![0].servers).toEqual([WEB_SEARCH_SERVER]);
  expect(WEB_SEARCH_SERVER.token).toBe("");
  expect(discoverMcpTools).toHaveBeenCalledTimes(1);
});
