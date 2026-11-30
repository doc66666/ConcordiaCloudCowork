# Agent：通用 MCP 与自定义 Skills

2026-11-25，`agent` 分支。Agent 仍在用户浏览器执行，复用 LangGraph、IndexedDB 历史、现有身份和文件接口。没有增加 Java Agent 后端。此前的“单服务、最多勾选 8 个工具、只有内置 Skill”限制已移除。

## 1. 能力范围

| 能力 | 实现 |
|---|---|
| 多个 MCP 服务 | 每服务独立地址、认证、传输和 ID，同名工具不会覆盖 |
| 远程接入 | Streamable HTTP、旧版 HTTP + SSE，可自动尝试连接类型 |
| 本机 stdio | 用户本机 Node 桥接按 `mcpServers` 配置启动程序 |
| 认证 | Bearer Token、自定义请求头、OAuth 授权码 + PKCE |
| 通用工具 | 不限定业务和原始名称；按需发现 JSON Schema，不限制为 8 个工具 |
| 输出 | 文本、结构化 JSON、大结果分页、图片/音频/二进制附件；图片可传视觉模型 |
| 其他 MCP 请求 | resources、resource templates、prompts 的列表/读取 |
| 自定义 Skill | 界面编辑、SKILL.md/ZIP/URL 导入、Agent 安装更新启停删除 |
| 附件与保存 | references/scripts/assets 原文，按用户保存在 IndexedDB，刷新后继续使用 |

“通用”指基于标准协议发现和调用，不必为每个工具写业务适配器；不等于实现所有 MCP 可选能力。sampling、elicitation、roots、任务扩展、订阅通知及厂商私有扩展尚未实现。依赖它们的服务仍需补适配。功能测试使用官方 SDK 创建的服务，不代表逐一验证了所有第三方提供商。

## 2. 界面接入

进入“空间助手 → 扩展能力 → 添加 HTTP / SSE 服务”：

1. 填名称、完整端点、传输类型。支持 HTTP(S)、局域网和查询参数；不能在 URL 用户名/密码字段放凭据。
2. 填服务自己的 Token 或请求头，例如 `{"X-API-Key":"你的值"}`。不会自动转发项目 JWT、cookie 或模型 API Key。
3. 单次 MCP 请求默认 60 秒，可调整；任务总时限在“执行预算”另设。
4. 点击“连接并接入服务”，发现后全部工具按需可用。可继续添加其他服务，无须逐个勾选。
5. 向助手说明任务，例如“从刚接入的笔记服务找项目模板，再创建一份说明文档”。

支持导入常见配置：

```json
{
  "mcpServers": {
    "notes": {
      "url": "https://example.com/mcp",
      "headers": { "X-API-Key": "服务自己的密钥" },
      "timeoutMs": 90000
    },
    "legacy": { "type": "sse", "url": "https://legacy.example.com/sse" }
  }
}
```

`type` 可填 `http/sse/auto`，默认 HTTP。JSON 导入在首次调用时连接。自动切换传输仅用于连接，不会重放业务工具。含 `command` 的配置交给本机桥接。

### OAuth 与浏览器限制

选 OAuth，点击“授权并接入服务”，在弹窗完成授权。可填预注册 Client ID，否则 SDK 尝试动态注册。提供方需登记回调 `页面Origin/mcp-oauth-callback.html`，例如 `http://127.0.0.1:5173/mcp-oauth-callback.html`。

实现校验 Origin、窗口来源、state，使用 PKCE 和 SDK 授权服务器发现信息。Token 保存在面板内存，支持 SDK 刷新令牌机制；实测覆盖授权码/PKCE，未逐一覆盖供应商刷新流程。只支持适合公共客户端的配置，网页不能保密保存 OAuth Client Secret。

直连服务必须允许页面实际 Origin、必要请求头及响应头。通常包括 Authorization、Content-Type、MCP-Protocol-Version、MCP-Session-Id；OAuth 还可能要求暴露 WWW-Authenticate。浏览器混合内容限制仍有效。

MCP 配置和凭据只保留在面板内存，关闭面板或切换账号/空间后清除；同空间切换 Agent 会话可复用。普通工具文本会随会话历史保存；工具图片/音频附件只保留当前轮，不把其 base64 复制到文本历史。

## 3. 本机 stdio / 无 CORS 桥接

浏览器不能启动 node/npx/uvx。本机桥接运行在用户自己的电脑，不消耗产品服务器资源：

```mermaid
flowchart LR
    A[浏览器 Agent] -->|HTTP + 本机 Token| B[127.0.0.1 Node 桥接]
    B -->|stdin/stdout| C[配置中的本机 MCP 程序]
    B -->|HTTP / SSE| D[无浏览器 CORS 的远程服务]
```

将配置保存到仓库外的个人文件，例如 `C:/Users/你的账号/mcp-servers.json`：

```json
{
  "mcpServers": {
    "local-tool": {
      "command": "node",
      "args": ["D:/your-mcp-server/dist/index.js"],
      "cwd": "D:/your-mcp-server",
      "env": { "TOOL_API_KEY": "服务自己的密钥" },
      "timeoutMs": 90000
    },
    "remote-tool": {
      "url": "https://example.com/mcp",
      "headers": { "X-API-Key": "服务自己的密钥" }
    }
  }
}
```

替换为相应服务官方给出的命令。`command` 和 `args` 分开，不能把整条 shell 命令放入 command。运行环境需先安装。验证程序可填 `node`，args 为本仓库 `frontend/web/scripts/mcp-fixture-service.mjs` 的绝对路径和 `--stdio`。

```powershell
cd D:\ConcordiaCloudCowork\frontend\web
npm ci
npm run agent:mcp-bridge -- --config C:\Users\你的账号\mcp-servers.json
```

默认 `http://127.0.0.1:4319`，终端输出随机 Token。网页“本机 stdio / 无 CORS 服务”填写地址/Token，点击导入桥接服务。环境变量 `MCP_BRIDGE_PORT` 改端口，`MCP_BRIDGE_TOKEN` 可指定固定个人 Token，`MCP_BRIDGE_ORIGINS` 指定逗号分隔的实际页面 Origin，默认允许 127.0.0.1:5173 和 localhost:5173。

桥接检查 Host、Origin、Token，只启动本机配置中的程序，不接受模型提供的启动命令。程序按本机用户权限运行，不是沙箱，文件范围等由对应 MCP 服务配置。Ctrl+C 清理启动的子进程；修改配置后重启再导入。上游连接复用，退出后清理，断开的客户端从缓存移除以便下次连接。

桥接只转发 tools/resources/prompts 请求，不宣称转发所有上游订阅能力。远程桥接使用静态 Token/请求头；OAuth 走浏览器直接接入，没有通用 OAuth 代理。

## 4. 通用工具如何接回 LangGraph

不把上百个外部定义一次塞进模型，而是提供四个固定模型工具：

| 工具 | 用途 |
|---|---|
| `list_mcp_tools` | serverId=null 列服务，否则关键词/分页读原名、描述和完整 JSON Schema |
| `call_mcp_tool` | serverId、原名 name、JSON 对象字符串 argumentsJson；本地校验再 tools/call |
| `read_mcp_result` | resultId/offset 读取本轮大结果后续原文，不重新执行外部操作 |
| `mcp_resource` | 列出/读取 resources、templates、prompts |

```mermaid
sequenceDiagram
    participant M as 模型
    participant G as 浏览器 LangGraph
    participant X as MCP 服务
    M->>G: list_mcp_tools(serverId, query)
    G->>X: initialize / tools/list
    X-->>M: 经 G 返回原名、说明、Schema
    M->>G: call_mcp_tool(serverId, name, argumentsJson)
    G->>G: 按服务 Schema 校验
    G->>X: tools/call
    X-->>G: content / structuredContent / isError
    G-->>M: 结果页、nextOffset、可选图片
    M->>G: read_mcp_result(resultId, nextOffset)
    G-->>M: 同一结果下一页，不重新执行
```

同名工具用服务 ID 区分，带点号等原名无需改成模型函数名。每任务仅连接实际使用的服务，第一次使用时缓存本轮目录。协议由官方 SDK 实现；目录协议分页由 SDK 处理，模型查询另行分页。

文本/JSON 保存在本轮结果库，每页 16000 字符；图片/音频/二进制单独展示，文本保留元数据。勾选“模型支持图片输入”才向模型发送 image_url。音频可播放下载，没有自动转写；链接结果不自动下载。任务结束清理结果库，历史保存实际读取的工具文本。

复用原 execute_tools 节点，外部工具保守按写操作串行处理。isError 返回模型调整参数；断网/超时/取消可能已经生效，不自动重试写入。停止会取消请求并关闭客户端，但不能保证撤销外部服务器已完成的操作。

## 5. 自定义 Skill 和 Agent 安装

“扩展能力 → 技能库”可新增编辑、上传 .md/.zip、URL 安装、启停删除。ZIP 每次一个 Skill，可带目录前缀，SKILL.md 同目录下的 references/scripts/assets 保留。URL 下载需要 CORS，使用不带凭据/查询参数/片段的原始文件地址，不跟随重定向；不兼容时上传文件，或通过 MCP 获取原文再安装。

```markdown
---
name: project-report
description: >
  根据当前空间资料整理项目进度，
  适用于日报和阶段总结。
metadata:
  version: "1"
---

# 编写进度说明
1. 查看用户明确指定的文档和会话，不编造已完成的事情。
2. 按完成项、问题、下一步整理。
3. 需要保存时调用已有文件工具并保留原内容。
```

支持 YAML 多行值和可选元数据，保留完整原文。运行时解释 name/description/正文，allowed-tools 等元数据不是授权。名称为最长 64 位小写字母、数字、单连字符。内置 write-document、edit-file、organize-workspace；同名用户版本优先。停用自定义版本使该技能不可加载；删除后重新使用内置版本。

可以直接对助手说：

> 请编写并安装 project-report Skill，用于阅读当前空间相关资料，整理完成项、问题和下一步。安装到我的技能库后立即加载，并展示关键步骤。

或：“使用已接入的 MCP 获取 SKILL.md 和参考文件，然后安装”。安装后本轮立即可用，不用改源码/构建/刷新。

| 模型工具 | 行为 |
|---|---|
| list_skills | 目录、来源、版本、启用状态，不加载全文 |
| load_skill | name/offset 分页加载正文、来源、附件目录 |
| read_skill_file | name/path/offset 读取包内附件原文，不执行脚本 |
| install_skill | markdown 或 url 二选一，files 可选；source 标注来源，新建 expectedVersion=null |
| manage_skill | name、expectedVersion、enable/disable/remove |

更新先读当前版本，再带 expectedVersion 提交。IndexedDB 同一读写事务完成版本比较和保存，避免会话之间静默覆盖；启停也推进版本。来源标签是溯源说明，不是可信签名。脚本附件只作为数据保存，需要执行时另接相应 MCP 工具，并遵循用户任务范围。

### 存储和上下文

IndexedDB 数据库 `concordia-agent-skills-v1`，仓库 skills，主键 `[ownerId, name]`：

| 字段 | 作用 |
|---|---|
| ownerId/name | 所属用户和技能名，账号隔离 |
| description/instructions | 目录说明、解析后的正文 |
| markdown | 包含 YAML 的完整原文 |
| files | 包内相对路径、内容、utf8/base64 编码 |
| source | 内置路径、上传名称、下载 URL 或模型注明的 MCP 来源 |
| enabled/version/updatedAt | 启用状态、修改版本、更新时间 |

初始上下文只放内置目录与自定义目录工具指引，按需加载正文。加载内容沿用原历史/压缩机制，不永久置顶所有 Skill。技能库独立保存，后续可重新加载。换浏览器/设备不自动同步，清除站点数据会删除本地库。

## 6. 预算、源码和验证

- 面板默认 32 次工具、300 秒，可设 1～256 次、30～1800 秒；程序调用未传工具预算时保留原 16 次。
- MCP 请求参数最多 2 Mi 字符，单 HTTP 响应流最多 32 MiB，本轮结果库约 32 Mi 字符；现有 110000 字符上下文预算保留，图片另计体积。
- SDK 目录最多追踪 256 页，模型每次列最多 100 个定义，没有服务总计 100 个工具的限制；测试服务提供 121 个工具。
- Skill 正文约 1 Mi 字符，ZIP 下载/展开 20 MiB、500 条目，base64 存储另有上限。拒绝越出包目录的路径。
- 原普通文件/Yjs 编辑边界、文件锁和后端权限不因扩展而改变。

| 源码 | 职责 |
|---|---|
| [mcp.ts](../frontend/web/src/agent/mcp.ts) | 协议连接、通用工具、分页、附件、取消 |
| [mcpOAuth.ts](../frontend/web/src/agent/mcpOAuth.ts) | PKCE 弹窗、回调、内存凭据 |
| [agent-mcp-bridge.mjs](../frontend/web/scripts/agent-mcp-bridge.mjs) | 本机桥接与进程生命周期 |
| [skillStore.ts](../frontend/web/src/agent/skillStore.ts) | YAML/ZIP/URL、IndexedDB 和版本 |
| [skills.ts](../frontend/web/src/agent/skills.ts) | 五个技能模型工具 |
| [AgentExtensions.tsx](../frontend/web/src/agent/AgentExtensions.tsx)、[SkillManager.tsx](../frontend/web/src/agent/SkillManager.tsx) | 配置与技能界面 |
| [runtime.ts](../frontend/web/src/agent/runtime.ts)、[graph.ts](../frontend/web/src/agent/graph.ts) | 接回原 Agent 图和工具执行 |

依赖官方 @modelcontextprotocol/client@2.4.0、桥接/测试用 @modelcontextprotocol/server@2.4.0、yaml 和 fflate。没有新增 Java/Rust 服务和数据库迁移。

在 frontend/web 复跑：

```powershell
npm test -- --maxWorkers=2 src/agent
npm run build
# 安装 Playwright/Chromium，或设置 PLAYWRIGHT_MODULE / AGENT_CHROMIUM 后：
npm run test:agent-extensions
npm run test:agent-ui
npm run test:agent-memory
```

扩展验证使用真实 Chromium、React、LangGraph、IndexedDB、SDK、HTTP/SSE/OAuth 及 stdio 子进程；模型 SSE 和 Core API 为测试桩。验证接入执行保存，不冒充付费模型自主规划验收；没有付费调用和压测。

覆盖 121 个工具、四条接入链路、同名区分、Schema 校验、大结果分页、图片、资源/提示词、取消、Agent 安装立即读取、UI 编辑、URL/ZIP、启停删除、刷新和凭据隔离。既有 UI 和记忆另行回归。

报告和截图在 `frontend/web/test-results/agent-general-extensions-browser/`（Git 忽略），后续发布记录仍单独归档测试分支。旧脚本入口 agent-extensions-browser.mjs 转发到新套件。

### 真实模型封版验收（2026-11-25）

另增 `npm run test:agent-final-real`：从被 Git 忽略的 `.secrets/agent-test.json`（或 AGENT_TEST_CONFIG）读取现有模型接入，真实浏览器调用模型，自行选择工具；Core/PostgreSQL/Redis/S3 都是真实服务，不拦截替换模型或业务响应。MCP 使用本机标准协议模板服务，非第三方供应商兼容性测试。

本轮 18 次真实模型请求、7 项场景全部通过：注册登录/建空间，来源会话，跨会话引用 + MCP + 创建文件，独占锁下修改原文件并保存，Agent 安装并立即加载 Skill，刷新后新会话使用 Skill，真实流式取消。保存前实际检查 PostgreSQL 租约，并验证同文件人工编辑请求返回 409；保存后正文与预期逐字一致、版本 0→1、活动锁清零。没有压测。

记录目录 `frontend/web/test-results/ccw_final_559f1b9aa050/` 包含报告、6 张截图、创建/修改正文、原文引用和 Skill；按既定规则保持 Git 忽略，后续发布归档至独立测试分支。测试创建的数据库、Redis、对象存储和数据卷均已清理。

依据：[Agent Skills 规范](https://agentskills.io/specification)、[MCP 传输规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)、[官方 SDK](https://github.com/modelcontextprotocol/typescript-sdk)。

继续阅读：[LangGraph 状态图](agent-state-graph.md) → [跨会话记忆](agent-memory.md) → [文件锁与保存](agent-file-editing.md)。

2026-12-01 归档更新：上述历史真实模型记录与本轮浏览器复验已保存至[独立测试提交](https://github.com/doc66666/ConcordiaCloudCowork/blob/5300431372da6f2b105f2d15f1239445b25aa5af/docs/testing/results/release-v1-20261201/README.md)，本轮未重跑付费模型。
