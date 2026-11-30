// Personal loopback bridge. Only explicit local configuration may start processes.
import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { randomBytes } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { Client, StreamableHTTPClientTransport, SSEClientTransport } from '@modelcontextprotocol/client';
import { StdioClientTransport } from '@modelcontextprotocol/client/stdio';
import { Server, WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';

export async function startBridge({ config, port = 4319, token = randomBytes(32).toString('hex'), origins = ['http://127.0.0.1:5173', 'http://localhost:5173'] }) {
  if (!token || !config?.mcpServers || typeof config.mcpServers !== 'object') throw new Error('Expected mcpServers and a nonempty bridge token');
  const entries = new Map(Object.entries(config.mcpServers)), clients = new Map(), downstream = new Set();
  const get = async name => {
    if (!entries.has(name)) throw new Error('Unknown configured server');
    if (!clients.has(name)) {
      const promise = (async () => {
        const item = entries.get(name), client = new Client({ name: 'concordia-local-bridge', version: '0.2.0' }, { capabilities: {}, listMaxPages: 256 });
        let transport;
        if (item.command) {
          // SDK spawns the executable with an argument array; never interpolate shell text.
          if (typeof item.command !== 'string' || (item.args && (!Array.isArray(item.args) || item.args.some(a => typeof a !== 'string')))) throw new Error('Invalid stdio command');
          transport = new StdioClientTransport({ command: item.command, args: item.args || [], cwd: item.cwd,
            ...(item.env ? { env: { ...Object.fromEntries(['PATH', 'Path', 'HOME', 'USERPROFILE', 'SYSTEMROOT', 'SystemRoot', 'APPDATA', 'LOCALAPPDATA', 'TEMP', 'TMP'].filter(k => process.env[k]).map(k => [k, process.env[k]])), ...item.env } } : {}), stderr: 'pipe' });
          transport.stderr?.on('data', () => {}); // Drain without logging credentials from third-party processes.
        } else {
          const url = new URL(item.url || item.endpoint);
          if (!['http:', 'https:'].includes(url.protocol)) throw new Error('Invalid upstream URL');
          const options = { requestInit: { headers: { ...item.headers, ...(item.token ? { Authorization: `Bearer ${item.token}` } : {}) }, redirect: 'error' } };
          transport = item.type === 'sse' ? new SSEClientTransport(url, options) : new StreamableHTTPClientTransport(url, options);
        }
        client.onclose = () => { if (clients.get(name) === promise) clients.delete(name); };
        try { await client.connect(transport, { timeout: item.timeoutMs || 60000 }); return client; }
        catch (error) { await client.close(); throw error; }
      })();
      clients.set(name, promise);
      promise.catch(() => { if (clients.get(name) === promise) clients.delete(name); });
    }
    return clients.get(name);
  };
  const server = http.createServer(async (req, res) => {
    const host = req.headers.host;
    if (![ `127.0.0.1:${server.address().port}`, `localhost:${server.address().port}` ].includes(host)) { res.writeHead(403); res.end(); return; }
    const origin = req.headers.origin;
    if (origin && !origins.includes(origin)) { res.writeHead(403); res.end(); return; }
    if (origin) res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, DELETE, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type, MCP-Protocol-Version, MCP-Session-Id, Last-Event-ID');
    res.setHeader('Access-Control-Expose-Headers', 'MCP-Session-Id, MCP-Protocol-Version');
    if (req.method === 'OPTIONS') { res.writeHead(204); res.end(); return; }
    if (req.headers.authorization !== `Bearer ${token}`) { res.writeHead(401); res.end(); return; }
    if (req.url === '/servers' && req.method === 'GET') {
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ servers: [...entries.keys()].map(id => ({ id, name: id })) })); return;
    }
    if (!req.url?.startsWith('/mcp/')) { res.writeHead(404); res.end(); return; }
    let mcp;
    try {
      const id = decodeURIComponent(req.url.slice(5)), upstream = await get(id), item = entries.get(id);
      let body = '';
      for await (const chunk of req) { body += chunk; if (body.length > 8 * 1024 * 1024) throw new Error('Request too large'); }
      const capabilities = upstream.getServerCapabilities() || {};
      // Advertise only the request capabilities actually forwarded here, not
      // upstream subscriptions/notifications or experimental extensions.
      mcp = new Server({ name: 'concordia-bridge', version: '0.2.0' }, { capabilities: {
        ...(capabilities.tools ? { tools: {} } : {}), ...(capabilities.resources ? { resources: {} } : {}),
        ...(capabilities.prompts ? { prompts: {} } : {}),
      } });
      downstream.add(mcp);
      const options = context => ({ signal: context.mcpReq.signal, timeout: item.timeoutMs || 60000 });
      if (capabilities.tools) {
        mcp.setRequestHandler('tools/list', (request, context) => upstream.listTools(request.params, options(context)));
        mcp.setRequestHandler('tools/call', (request, context) => upstream.callTool(request.params, options(context)));
      }
      if (capabilities.resources) {
        mcp.setRequestHandler('resources/list', (request, context) => upstream.listResources(request.params, options(context)));
        mcp.setRequestHandler('resources/templates/list', (request, context) => upstream.listResourceTemplates(request.params, options(context)));
        mcp.setRequestHandler('resources/read', (request, context) => upstream.readResource(request.params, options(context)));
      }
      if (capabilities.prompts) {
        mcp.setRequestHandler('prompts/list', (request, context) => upstream.listPrompts(request.params, options(context)));
        mcp.setRequestHandler('prompts/get', (request, context) => upstream.getPrompt(request.params, options(context)));
      }
      const transport = new WebStandardStreamableHTTPServerTransport({ sessionIdGenerator: undefined, enableJsonResponse: true });
      const cancel = new AbortController();
      res.on('close', () => { cancel.abort(); void mcp?.close(); downstream.delete(mcp); });
      await mcp.connect(transport);
      const response = await transport.handleRequest(new Request(`http://${host}${req.url}`, { method: req.method, headers: req.headers,
        ...(body ? { body } : {}), signal: cancel.signal }));
      for (const [key, value] of response.headers) res.setHeader(key, value);
      res.writeHead(response.status); res.end(await response.text());
    } catch {
      if (!res.destroyed && !res.headersSent) { res.writeHead(502, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ error: 'Configured MCP service unavailable; check local config and installed executable.' })); }
    } finally { if (mcp) { await mcp.close(); downstream.delete(mcp); } }
  });
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(port, '127.0.0.1', resolve); });
  return { url: `http://127.0.0.1:${server.address().port}`, token, close: async () => {
    server.closeAllConnections(); await Promise.allSettled([...downstream].map(c => c.close()));
    await Promise.allSettled([...clients.values()].map(async promise => (await promise).close()));
    await new Promise(resolve => server.close(resolve));
  } };
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const file = process.argv[process.argv.indexOf('--config') + 1];
  if (!process.argv.includes('--config') || !file) throw new Error('Usage: npm run agent:mcp-bridge -- --config /path/to/mcp.json');
  const bridge = await startBridge({ config: JSON.parse(await readFile(file, 'utf8')), port: Number(process.env.MCP_BRIDGE_PORT || 4319),
    token: process.env.MCP_BRIDGE_TOKEN, ...(process.env.MCP_BRIDGE_ORIGINS ? { origins: process.env.MCP_BRIDGE_ORIGINS.split(',') } : {}) });
  console.log(`Bridge: ${bridge.url}\nToken (copy into your Agent panel): ${bridge.token}`);
  const stop = async () => { await bridge.close(); process.exit(0); };
  process.once('SIGINT', stop); process.once('SIGTERM', stop);
}
