// Local, read-only MCP example. The application does not need this server in production.
import http from 'node:http';
import { pathToFileURL } from 'node:url';
import { McpServer, WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';
import { z } from 'zod';

export async function startDemo({ port = 0, origin = 'http://127.0.0.1:5173', token = '', onRequest = () => {},
  // Browser tests can simulate failure/cancellation without touching business data.
  outline = async topic => `# ${topic}\n\n## 目标\n\n## 使用方法\n\n## 限制\n\n## 下一步`,
  description = () => '提供项目说明的 Markdown 结构模板，只返回文本，不读写项目文件。',
} = {}) {
  const active = new Set();
  const httpServer = http.createServer(async (req, res) => {
    if (req.headers.origin && req.headers.origin !== origin) { res.writeHead(403); res.end(); return; }
    const allowedHosts = new Set([`127.0.0.1:${httpServer.address().port}`, `localhost:${httpServer.address().port}`]);
    if (!allowedHosts.has(req.headers.host)) { res.writeHead(403); res.end(); return; }
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'POST, GET, DELETE, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization, MCP-Protocol-Version, MCP-Session-Id, Last-Event-ID');
    res.setHeader('Access-Control-Expose-Headers', 'MCP-Protocol-Version, MCP-Session-Id');
    if (req.method === 'OPTIONS') { res.writeHead(204); res.end(); return; }
    if (req.url !== '/mcp') { res.writeHead(404); res.end(); return; }
    if (token && req.headers.authorization !== `Bearer ${token}`) { res.writeHead(401); res.end(); return; }
    const mcp = new McpServer({ name: 'concordia-demo', version: '0.1.0' });
    const transport = new WebStandardStreamableHTTPServerTransport({ sessionIdGenerator: undefined, enableJsonResponse: true });
    active.add(mcp);
    mcp.registerTool('document_outline', { description: description(), inputSchema: z.object({ topic: z.string().min(1).max(100) }),
      annotations: { readOnlyHint: true } }, async ({ topic }) => ({ content: [{ type: 'text', text: await outline(topic) }] }));
    mcp.registerTool('text_length', { description: '计算传入文本的字符数，不保存内容。',
      inputSchema: z.object({ text: z.string().max(10000) }), annotations: { readOnlyHint: true } }, async ({ text }) => ({ content: [{ type: 'text', text: JSON.stringify({ characters: [...text].length }) }] }));
    const aborted = new AbortController();
    res.on('close', () => { aborted.abort(); void mcp.close(); active.delete(mcp); });
    try {
      let body = '';
      for await (const chunk of req) { body += chunk; if (body.length > 65536) throw new Error('request too large'); }
      const parsed = body ? JSON.parse(body) : null;
      onRequest({ method: req.method, rpc: parsed, authorization: req.headers.authorization, cookie: req.headers.cookie });
      await mcp.connect(transport);
      const response = await transport.handleRequest(new Request(`http://${req.headers.host}/mcp`, {
        method: req.method, headers: req.headers, ...(body ? { body } : {}), signal: aborted.signal,
      }));
      for (const [key, value] of response.headers) res.setHeader(key, value);
      res.writeHead(response.status); res.end(await response.text());
    } catch {
      if (!res.destroyed) { res.writeHead(500); res.end('MCP demo failed'); }
    } finally { await mcp.close(); active.delete(mcp); }
  });
  await new Promise((resolve, reject) => { httpServer.once('error', reject); httpServer.listen(port, '127.0.0.1', resolve); });
  return { endpoint: `http://127.0.0.1:${httpServer.address().port}/mcp`, close: async () => {
    await Promise.all([...active].map(server => server.close()));
    httpServer.closeAllConnections(); await new Promise(resolve => httpServer.close(resolve));
  } };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const demo = await startDemo({ port: Number(process.env.MCP_DEMO_PORT || 4318),
    origin: process.env.MCP_DEMO_ORIGIN || 'http://127.0.0.1:5173', token: process.env.MCP_DEMO_TOKEN || '' });
  console.log(`Read-only MCP demo: ${demo.endpoint}`);
  const stop = async () => { await demo.close(); process.exit(0); };
  process.once('SIGINT', stop); process.once('SIGTERM', stop);
}
