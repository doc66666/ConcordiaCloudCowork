# Agent 上下文与联网功能验收

日期：2026-12-11。无压测，无部署变更。

- 前端测试：256 通过，0 失败，54 个测试套件。
- TypeScript 检查、Vite 生产构建通过；仍有已有的大 bundle 提示。
- 真实 Chromium/Edge 浏览器、React、LangGraph、IndexedDB：最新 4 组记忆/压缩流程通过。
- 真实 Exa MCP 发现、一次公共搜索、一次网页正文读取通过：见 report-live-search.json。整个该轮浏览器验收 5 组通过。
- 模型推理使用确定性 SSE 测试替身，身份/空间使用隔离测试 fixture；未调用付费模型，也不声称覆盖其自主规划能力或云端后端验收。
- 针对供应商上下文超限注入真实 HTTP 400，实际 LangChain SDK 包装为 ContextOverflowError；验证整理后继续、摘要 JSON 不泄漏到普通回答。
- 单元/运行时另验证写操作只执行一次、丢弃的浏览正文不进入长期摘要、原始快照/索引恢复、账号与来源隔离、原文分页、取消和存储失败。

截图：01-selective-memory.png、02-compaction-continued.png、03-reference-index.png、04-live-search.png。

复跑：npm run test:agent-context；LIVE_WEB_SEARCH=1 增加外部联网测试。配置 PLAYWRIGHT_MODULE 和 AGENT_CHROMIUM 复用现有浏览器，不需要启动服务端或数据库。
