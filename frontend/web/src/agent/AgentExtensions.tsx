import { useEffect, useRef, useState } from "react";
import { discoverMcpTools, type McpSelection } from "./mcp";
import { BrowserMcpOAuth } from "./mcpOAuth";
import SkillManager from "./SkillManager";
import type { AgentExtensions as ExtensionOptions } from "./runtime";
import { WEB_SEARCH_SERVER } from "./webSearch";

export function parseMcpConfig(text: string): McpSelection[] {
  const input = JSON.parse(text), entries = input.mcpServers ?? input.servers ?? input;
  if (!entries || Array.isArray(entries) || typeof entries !== "object") throw new Error("MCP 配置应为服务名称到配置的 JSON 对象。");
  return Object.entries(entries).map(([name, raw]) => {
    if (!raw || Array.isArray(raw) || typeof raw !== "object") throw new Error(`${name} 的配置应为 JSON 对象。`);
    const item = raw as Record<string, unknown>;
    if (item.command) throw new Error("stdio 配置请交给本机桥接程序启动，再导入桥接服务。");
    if (typeof (item.url ?? item.endpoint) !== "string") throw new Error(`${name} 缺少 url。`);
    return { id: crypto.randomUUID(), name, endpoint: String(item.url ?? item.endpoint), token: String(item.token ?? ""),
      headers: item.headers as Record<string, string> | undefined,
      timeoutMs: typeof item.timeoutMs === "number" && Number.isFinite(item.timeoutMs) && item.timeoutMs > 0 ? item.timeoutMs : undefined,
      transport: item.type === "sse" ? "sse" : item.type === "auto" ? "auto" : "http" };
  });
}
export default function AgentExtensions({ value, onChange, busy, onDiscovering, ownerId = 0, revision = 0 }: {
  value: ExtensionOptions; onChange: (value: ExtensionOptions) => void; busy: boolean; onDiscovering: (value: boolean) => void;
  ownerId?: number; revision?: number;
}) {
  const [endpoint, setEndpoint] = useState(""), [token, setToken] = useState(""), [name, setName] = useState("");
  const [transport, setTransport] = useState<"http" | "sse" | "auto">("http");
  const [timeoutSeconds, setTimeoutSeconds] = useState(60);
  const [headers, setHeaders] = useState("{}"), [configText, setConfigText] = useState("");
  const [auth, setAuth] = useState<"token" | "oauth">("token"), [clientId, setClientId] = useState("");
  const [bridgeUrl, setBridgeUrl] = useState("http://127.0.0.1:4319"), [bridgeToken, setBridgeToken] = useState("");
  const [discovering, setDiscovering] = useState(false), [message, setMessage] = useState("");
  const controller = useRef<AbortController | null>(null), authorizations = useRef<BrowserMcpOAuth[]>([]);
  const servers = value.servers ?? (value.mcp ? [value.mcp] : []);
  useEffect(() => () => { controller.current?.abort(); for (const session of authorizations.current) session.dispose(); }, []);
  const update = (next: McpSelection[]) => onChange({ ...value, mcp: undefined, servers: next });
  async function action(work: (signal: AbortSignal) => Promise<void>) {
    const abort = new AbortController(); controller.current = abort; setDiscovering(true); onDiscovering(true); setMessage("");
    try { await work(abort.signal); } catch (error) { if (!abort.signal.aborted) setMessage(error instanceof Error ? error.message : "配置失败。"); }
    finally { if (!abort.signal.aborted) { controller.current = null; setDiscovering(false); onDiscovering(false); } }
  }
  function add() {
    let oauth: BrowserMcpOAuth | undefined;
    try { if (auth === "oauth") { oauth = new BrowserMcpOAuth(clientId); oauth.open(); authorizations.current.push(oauth); } }
    catch (error) { setMessage(String(error)); return; }
    void action(async signal => {
      try {
        const customHeaders = JSON.parse(headers);
        if (!customHeaders || Array.isArray(customHeaders) || Object.values(customHeaders).some(v => typeof v !== "string")) throw new Error("请求头应为字符串值的 JSON 对象。");
        const config: McpSelection = { id: crypto.randomUUID(), name: name.trim() || new URL(endpoint).hostname,
          endpoint, token: auth === "token" ? token : "", headers: customHeaders, transport, oauth,
          timeoutMs: Math.max(1, Number.isFinite(timeoutSeconds) ? timeoutSeconds : 60) * 1000 };
        const result = await discoverMcpTools(config, signal); signal.throwIfAborted();
        update([...servers, config]); setMessage(`已接入 ${config.name}，发现 ${result.tools.length} 个工具，全部可按需调用。`);
      } finally { oauth?.closePopup(); }
    });
  }
  const blocked = busy || discovering;
  return <details className="agent-extensions">
    <summary>扩展能力 <span>Skills {value.skills ? "已启用" : "已停用"} · {servers.length} 个 MCP 服务</span></summary>
    <label className="agent-extension-choice"><input type="checkbox" checked={value.skills} disabled={blocked}
      onChange={event => onChange({ ...value, skills: event.target.checked })} />使用 Skills（内置与自定义）</label>
    <SkillManager ownerId={ownerId} disabled={blocked} revision={revision} />
    <div className="agent-setting-card">
      <h3>联网搜索</h3>
      <p>让当前模型通过搜索工具查找资料，再按需读取网页。与模型品牌无关。</p>
      <button type="button" disabled={blocked || servers.some(s => s.id === WEB_SEARCH_SERVER.id)} onClick={() => void action(async signal => {
        const result = await discoverMcpTools(WEB_SEARCH_SERVER, signal); signal.throwIfAborted();
        if (!result.tools.some(t => t.name === "web_search_exa")) throw new Error("该服务没有返回搜索工具，请稍后重试或配置其他搜索 MCP。");
        update([...servers, { ...WEB_SEARCH_SERVER }]); setMessage("联网搜索已接入，可在对话中要求搜索并引用来源。");
      })}>{servers.some(s => s.id === WEB_SEARCH_SERVER.id) ? "联网搜索已接入" : "接入联网搜索（Exa）"}</button>
      <small>查询发送至 Exa；提供限额试用，额度和可用性由服务方决定。也可以在下方配置自己的搜索 MCP。</small>
    </div>
    <p className="agent-extension-caption">MCP 服务</p>
    <small>启用服务后，其工具可按任务调用；输入发往该服务，结果交给模型。不再要求逐个勾选工具。</small>
    {servers.map((server, i) => <div className="agent-skill-row" key={server.id || i}>
      <strong>{server.name || `服务 ${i + 1}`}</strong><small>{server.transport || "http"} · 已启用</small>
      <button disabled={blocked} onClick={() => { server.oauth?.dispose(); update(servers.filter((_, j) => j !== i)); }}>移除服务</button>
    </div>)}
    <details><summary>添加 HTTP / SSE 服务</summary>
      <label>服务名称<input aria-label="MCP 服务名称" value={name} disabled={blocked} onChange={e => setName(e.target.value)} /></label>
      <label>MCP 服务地址<input type="url" aria-label="MCP 服务地址" value={endpoint} disabled={blocked} onChange={e => setEndpoint(e.target.value)} /></label>
      <label>传输协议<select aria-label="MCP 传输协议" value={transport} disabled={blocked} onChange={e => setTransport(e.target.value as typeof transport)}>
        <option value="http">Streamable HTTP</option><option value="sse">旧版 HTTP + SSE</option><option value="auto">自动尝试 HTTP / SSE</option>
      </select></label>
      <label>单次请求时限（秒）<input aria-label="MCP 请求时限" type="number" min={1} value={timeoutSeconds} disabled={blocked} onChange={e => setTimeoutSeconds(Number(e.target.value))} /></label>
      <label>认证<select aria-label="MCP 认证方式" value={auth} disabled={blocked} onChange={e => setAuth(e.target.value as typeof auth)}>
        <option value="token">无认证 / Bearer Token / 自定义头</option><option value="oauth">OAuth 授权（PKCE）</option>
      </select></label>
      {auth === "token" ? <label>MCP Token<input type="password" aria-label="MCP Token" value={token} autoComplete="off" disabled={blocked} onChange={e => setToken(e.target.value)} /></label>
        : <label>OAuth Client ID（可选）<input aria-label="MCP OAuth Client ID" value={clientId} disabled={blocked} onChange={e => setClientId(e.target.value)} /></label>}
      <label>自定义请求头 JSON<textarea aria-label="MCP 自定义请求头" rows={3} value={headers} disabled={blocked} onChange={e => setHeaders(e.target.value)} /></label>
      <button disabled={blocked || !endpoint.trim()} onClick={add}>{auth === "oauth" ? "授权并接入服务" : "连接并接入服务"}</button>
    </details>
    <details><summary>导入 mcpServers JSON</summary>
      <textarea aria-label="MCP 配置 JSON" rows={5} value={configText} disabled={blocked} onChange={e => setConfigText(e.target.value)} />
      <button disabled={blocked || !configText.trim()} onClick={() => { try { update([...servers, ...parseMcpConfig(configText)]); setMessage("已导入远程服务，首次调用时连接。"); } catch (e) { setMessage(String(e)); } }}>导入配置</button>
    </details>
    <details><summary>本机 stdio / 无 CORS 服务</summary>
      <small>先按文档运行 npm run agent:mcp-bridge -- --config 配置文件。桥接仅读取你配置的命令，不接受模型提供的启动命令。</small>
      <label>桥接地址<input aria-label="MCP 桥接地址" value={bridgeUrl} disabled={blocked} onChange={e => setBridgeUrl(e.target.value)} /></label>
      <label>桥接 Token<input aria-label="MCP 桥接 Token" type="password" value={bridgeToken} autoComplete="off" disabled={blocked} onChange={e => setBridgeToken(e.target.value)} /></label>
      <button disabled={blocked || !bridgeToken} onClick={() => void action(async signal => {
        const base = new URL(bridgeUrl); if (!['http:', 'https:'].includes(base.protocol)) throw new Error("桥接须使用 HTTP(S)。");
        const response = await fetch(new URL('/servers', base), { signal, headers: { Authorization: `Bearer ${bridgeToken}` }, credentials: "omit", redirect: "error" });
        if (!response.ok) throw new Error("无法读取本机桥接服务列表。");
        const data = await response.json() as { servers: { id: string; name: string }[] };
        update([...servers, ...data.servers.map(server => ({ id: crypto.randomUUID(), name: server.name,
          endpoint: new URL(`/mcp/${encodeURIComponent(server.id)}`, base).href, token: bridgeToken, transport: "http" as const }))]);
        setMessage(`已导入 ${data.servers.length} 个桥接服务。`);
      })}>导入桥接服务</button>
    </details>
    <details><summary>执行预算</summary>
      <label>工具调用上限<input aria-label="Agent 工具预算" type="number" min={1} max={256} value={value.maxToolCalls ?? 32} disabled={blocked}
        onChange={e => onChange({ ...value, maxToolCalls: Number(e.target.value) })} /></label>
      <label>任务时限（秒）<input aria-label="Agent 任务时限" type="number" min={30} max={1800} value={value.timeoutSeconds ?? 300} disabled={blocked}
        onChange={e => onChange({ ...value, timeoutSeconds: Number(e.target.value) })} /></label>
    </details>
    <small>MCP 凭据仅存当前面板内存，关闭或切换空间后清除。不会自动转发项目 JWT 或模型密钥。</small>
    {discovering && <button onClick={() => { controller.current?.abort(); authorizations.current.forEach(a => a.closePopup()); controller.current = null; setDiscovering(false); onDiscovering(false); }}>取消连接</button>}
    {message && <p className="agent-extension-message" role="status">{message}</p>}
  </details>;
}
