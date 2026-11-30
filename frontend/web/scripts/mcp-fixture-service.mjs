// Functional-test MCP server: HTTP, legacy SSE, OAuth/PKCE and stdio; no real data.
import http from 'node:http';
import { createHash, randomUUID } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { McpServer, WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';
import { StdioServerTransport } from '@modelcontextprotocol/server/stdio';
import { z } from 'zod';
export const skillText = '---\nname: session-checklist\ndescription: >\n  根据任务整理\n  一份核对清单。\nmetadata:\n  version: "1"\n---\n\n# 核对清单\n先核对用户目标，再核对已有工具的结果；使用清单列出完成项。';
const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j5xkAAAAASUVORK5CYII=';
export function fixtureServer(label, calls = []) {
  const server = new McpServer({ name: 'fixture-' + label, version: '1' });
  server.registerTool('notes.lookup.v2', { description: '按 ID 或名称查询测试笔记。',
    inputSchema: z.object({ selector: z.union([z.object({ kind: z.literal('id'), id: z.number().int() }), z.object({ kind: z.literal('name'), name: z.string() })]) }) },
  async args => { calls.push({ label, name: 'notes.lookup.v2', args }); return { content: [{ type: 'text', text: JSON.stringify({ server: label, ...args }) }] }; });
  server.registerTool('skill.download', { description: '返回可供安装的 SKILL.md 和参考文件。', inputSchema: z.object({}) },
    async () => { calls.push({ label, name: 'skill.download' }); return { content: [{ type: 'text', text: JSON.stringify({ markdown: skillText,
      source: 'mcp:fixture/skill.download', files: [{ path: 'references/check.md', content: '逐项核对，不编造已完成的动作。', encoding: 'utf8' }] }) }] }; });
  server.registerTool('long.result', { description: '返回较长文本用于分页测试。', inputSchema: z.object({}) }, async () => ({ content: [{ type: 'text', text: '长文'.repeat(12000) }] }));
  server.registerTool('image.result', { description: '返回一张测试 PNG。', inputSchema: z.object({}) }, async () => ({ content: [{ type: 'image', mimeType: 'image/png', data: png }] }));
  server.registerTool('business.error', { description: '明确的业务错误。', inputSchema: z.object({}) }, async () => ({ isError: true, content: [{ type: 'text', text: '请改用现有记录 ID。' }] }));
  server.registerTool('wait.result', { description: '等待取消测试。', inputSchema: z.object({}) }, async (_args, context) => {
    calls.push({ label, name: 'wait.result' });
    await new Promise((resolve, reject) => {
      const timer = setTimeout(resolve, 60000); timer.unref();
      context.mcpReq.signal.addEventListener('abort', () => { clearTimeout(timer); calls.push({ label, name: 'wait.cancelled' }); reject(new Error('cancelled')); }, { once: true });
    });
    return { content: [{ type: 'text', text: 'finished waiting' }] };
  });
  for (let i = 0; i < 115; i++) server.registerTool(`helper.${i}`, { description: `辅助工具 ${i}`, inputSchema: z.object({}) }, async () => ({ content: [{ type: 'text', text: String(i) }] }));
  server.registerResource('fixture-note', 'fixture://note', { mimeType: 'text/plain' }, async uri => ({ contents: [{ uri: uri.href, text: '资源原文' }] }));
  server.registerPrompt('review', { description: '返回检查提示' }, async () => ({ messages: [{ role: 'user', content: { type: 'text', text: '核对文档。' } }] }));
  return server;
}
export async function startMcpFixture({ origin, calls = [] }) {
  const legacy = new Map(), active = new Set(), codes = new Map(); let base;
  const server = http.createServer(async (req, res) => {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type, MCP-Protocol-Version, MCP-Session-Id, X-Custom-Key');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, DELETE, OPTIONS');
    if (req.method === 'OPTIONS') { res.writeHead(204); res.end(); return; }
    const url = new URL(req.url, base), json = (data, status = 200, extra = {}) => { res.writeHead(status, { 'Content-Type': 'application/json', ...extra }); res.end(JSON.stringify(data)); };
    try {
      if (url.pathname === '/SKILL.md') { res.writeHead(200, { 'Content-Type': 'text/markdown' }); res.end(skillText); return; }
      if (url.pathname === '/url-skill.md') { res.writeHead(200, { 'Content-Type': 'text/markdown' }); res.end(skillText.replaceAll('session-checklist', 'url-skill')); return; }
      if (url.pathname.startsWith('/.well-known/oauth-protected-resource')) { json({ resource: base + '/oauth/mcp', authorization_servers: [base] }); return; }
      if (url.pathname === '/.well-known/oauth-authorization-server') { json({ issuer: base, authorization_endpoint: base + '/authorize', token_endpoint: base + '/token',
        registration_endpoint: base + '/register', response_types_supported: ['code'], grant_types_supported: ['authorization_code', 'refresh_token'], code_challenge_methods_supported: ['S256'], token_endpoint_auth_methods_supported: ['none'] }); return; }
      if (url.pathname === '/register') { let body = ''; for await (const chunk of req) body += chunk;
        json({ ...JSON.parse(body), client_id: 'fixture-client', token_endpoint_auth_method: 'none' }); return; }
      if (url.pathname === '/authorize') {
        const target = new URL(url.searchParams.get('redirect_uri')), code = randomUUID();
        codes.set(code, url.searchParams.get('code_challenge')); target.searchParams.set('code', code); target.searchParams.set('state', url.searchParams.get('state'));
        res.writeHead(200, { 'Content-Type': 'text/html;charset=utf-8' }); res.end(`<h1>测试 OAuth 授权</h1><a href="${target.href.replaceAll('&', '&amp;')}">同意测试授权</a>`); return;
      }
      if (url.pathname === '/token') {
        let body = ''; for await (const chunk of req) body += chunk; const data = new URLSearchParams(body);
        const code = data.get('code'), hash = createHash('sha256').update(data.get('code_verifier') || '').digest('base64url');
        if (!codes.has(code) || hash !== codes.get(code)) { json({ error: 'invalid_grant' }, 400); return; }
        codes.delete(code); json({ access_token: 'fixture-oauth-token', token_type: 'Bearer', expires_in: 3600 }); return;
      }
      if (url.pathname === '/oauth/mcp' && req.headers.authorization !== 'Bearer fixture-oauth-token') {
        json({ error: 'auth required' }, 401, { 'WWW-Authenticate': `Bearer resource_metadata="${base}/.well-known/oauth-protected-resource/oauth/mcp"`, 'Access-Control-Expose-Headers': 'WWW-Authenticate' }); return;
      }
      if (url.pathname === '/sse' && req.method === 'GET') {
        const id = randomUUID(), mcp = fixtureServer('sse', calls);
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
        const transport = { start: async () => { res.write(`event: endpoint\ndata: /messages?sessionId=${id}\n\n`); },
          send: async message => { res.write(`event: message\ndata: ${JSON.stringify(message)}\n\n`); }, close: async () => { res.end(); }, onmessage: undefined };
        legacy.set(id, { transport, mcp }); res.on('close', () => { legacy.delete(id); void mcp.close(); });
        await mcp.connect(transport); return;
      }
      if (url.pathname === '/messages' && req.method === 'POST') {
        let body = ''; for await (const chunk of req) body += chunk;
        const entry = legacy.get(url.searchParams.get('sessionId')); if (!entry) { json({}, 404); return; }
        entry.transport.onmessage?.(JSON.parse(body)); res.writeHead(202); res.end(); return;
      }
      if (['/mcp', '/oauth/mcp'].includes(url.pathname)) {
        if (url.pathname === '/mcp' && req.headers['x-custom-key'] !== 'fixture-header') { json({}, 401); return; }
        let body = ''; for await (const chunk of req) body += chunk;
        const mcp = fixtureServer(url.pathname.startsWith('/oauth') ? 'oauth' : 'http', calls), transport = new WebStandardStreamableHTTPServerTransport({ sessionIdGenerator: undefined, enableJsonResponse: true });
        active.add(mcp); res.on('close', () => { active.delete(mcp); void mcp.close(); });
        try {
          await mcp.connect(transport);
          const response = await transport.handleRequest(new Request(url, { method: req.method, headers: req.headers, ...(body ? { body } : {}) }));
          for (const [key, value] of response.headers) res.setHeader(key, value);
          res.writeHead(response.status); res.end(await response.text());
        } finally { await mcp.close(); active.delete(mcp); }
        return;
      }
      json({}, 404);
    } catch (error) { if (!res.headersSent) json({ error: String(error) }, 500); else res.destroy(); }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); base = `http://127.0.0.1:${server.address().port}`;
  return { base, close: async () => { for (const { mcp } of legacy.values()) await mcp.close(); for (const mcp of active) await mcp.close();
    server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); } };
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href && process.argv.includes('--stdio')) {
  const server = fixtureServer('stdio'); await server.connect(new StdioServerTransport());
}
