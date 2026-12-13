# 客户端 Agent：阶段一接入验证与后续文件锁边界

> 2026-11-17：当前入口已改为显式 LangGraph 状态图，见[状态图说明](agent-state-graph.md)。本篇保留阶段一历史，不作为当前工具能力清单。

> 最新阶段已增加[创建、邀请与文件管理工具](agent-business-tools.md)，当前预算为 16 次工具调用、40 个图步骤。下文旧预算与尚未实现描述均为对应阶段的历史记录。

> 本篇保留阶段一的设计与验收记录。当前代码已进入[第二阶段：文件锁与客户端编辑保存](agent-file-editing.md)：新增三个文件工具，预算改为 10 次工具调用、24 个图步骤、2048 输出 token；普通 FILE 的租约已落地。下文“尚未实现”和“下一阶段”均指阶段一时点。最终采用 PG 同一行锁事务校验随机 token，无须额外增加跨存储 fencing epoch。

当前阶段把 **LangChain.js 的 Agent 循环运行在浏览器中**，使用用户填写的 OpenAI 兼容模型地址，接通模型调用、只读工具、流式回复和取消。它复用当前登录会话访问 Concordia，不增加后台 Agent 服务。

**本阶段没有实现文件编辑锁、正文读取、文件修改上传、成员管理或后台任务。** 当前只开放 `current_user`、`list_nodes` 两个工具。不要把“模型说可以编辑文件”当成已有能力；实际能力由工具白名单决定。

## 1. 从哪里使用

1. 按已有方式启动 Concordia 的 Core 服务、依赖和前端，登录自己的账号。
2. 选择一个协作空间，点击页面顶部的“空间助手”。不选择空间也能查看当前身份，但不能列目录。
3. 在“模型接入配置”填写 API 地址、模型名称和自己的 API Key。
4. 输入：`请查看我的身份，并列出当前空间根目录中的文件和文件夹。`
5. 点击“开始执行”，观察“工具执行记录”和逐步出现的回复。
6. 执行中可点击“停止”；关闭面板或切换空间、账号也会取消当前任务。

界面当前默认地址是 `https://api.deepseek.com/v1`，默认模型名称是 `deepseek-flash`。这只是可修改的接入值，模型名称仍以当前供应商账号实际可用的模型为准。填写的是 API 基地址，不是控制台网页地址，也不要再附加 `/chat/completions`。

浏览器直接请求模型服务，因此供应商必须允许网页跨域请求，并支持 Chat Completions 的工具调用和流式响应。某些声称“OpenAI 兼容”的中转仅支持普通文本对话，不能据此推断工具调用也兼容。当前没有 Anthropic 原生协议适配，也没有绕过跨域限制的服务器代理。

若仅需安装、启动新增前端功能，在 `frontend/web` 执行：

```powershell
npm ci
npm run dev
```

Node.js 要求 `>=22.12.0`。使用项目中的 `package-lock.json` 安装，不手动将依赖升级到最新版本。Agent 无须另开 Java、Rust 或 Node 后台进程；目录查询仍然需要已有业务后端正常运行。

## 2. 一次任务怎样执行

```mermaid
sequenceDiagram
    actor U as 当前登录用户
    participant UI as 浏览器空间助手
    participant LC as 浏览器 LangChain Agent
    participant M as 用户配置的模型服务
    participant API as 现有 ApiClient / Core
    U->>UI: 输入任务，点击开始
    UI->>LC: 问题、当前身份、当前空间、AbortSignal
    LC->>M: 问题、系统提示、两个工具的定义
    M-->>LC: tool_call: current_user / list_nodes
    LC->>LC: Zod 校验参数；检查登录身份和取消状态
    opt list_nodes
        LC->>API: GET 当前空间节点列表，沿用登录会话
        API-->>LC: 已经权限校验的节点元数据
    end
    LC->>M: ToolMessage：精简后的工具结果
    M-->>LC: 流式文本片段，或下一次工具调用
    LC-->>UI: text / tool 事件
    UI-->>U: 追加回复与调用记录
    opt 用户停止、关闭面板或切换上下文
        UI->>LC: abort()
        LC->>M: 中止客户端请求/读取
        LC->>API: 中止工具请求；丢弃迟到结果
    end
```

模型只会生成“想调用哪个工具、参数是什么”。真正执行 JavaScript 函数的是浏览器里的 LangChain。模型没有直接获得 JWT，也没有任意访问业务 API 的工具。

一次循环可以理解成以下四步：

1. 把问题和可用工具的说明发给模型。
2. 模型返回 `tool_call`，例如要求列出根目录。
3. LangChain 校验参数、调用我们定义的函数，把函数返回值作为工具消息回传给模型。
4. 模型根据真实结果回答；如仍需信息，可以再次调用工具，直到结束或达到限制。

这里选用 LangChain 是复用工具调用循环、消息组织和流式接口。业务工具、身份边界、取消、调用预算和界面由本项目实现。它不是训练模型，也不是在 Core 服务里运行大模型。

## 3. 源码、依赖及职责

| 位置 | 职责 |
| --- | --- |
| [`frontend/web/src/agent/runtime.ts`](../frontend/web/src/agent/runtime.ts) | 地址校验、模型适配、两个工具、Agent 循环、预算、取消和错误归一化 |
| [`frontend/web/src/agent/AgentPanel.tsx`](../frontend/web/src/agent/AgentPanel.tsx) | 模型配置、任务输入、流式输出、工具记录、停止与卸载清理 |
| [`frontend/web/src/agent/agent.css`](../frontend/web/src/agent/agent.css) | 助手侧面板样式和窄屏布局 |
| [`frontend/web/src/App.tsx`](../frontend/web/src/App.tsx) | “空间助手”入口，按需加载，按账号和空间重建面板 |
| [`frontend/web/src/api.ts`](../frontend/web/src/api.ts) | 原有登录会话、Bearer 请求、令牌刷新、业务响应解包 |
| [`frontend/web/src/agent/runtime.test.ts`](../frontend/web/src/agent/runtime.test.ts) | 工具白名单、参数、身份切换、取消和预算的功能测试源码 |
| [`frontend/web/src/agent/AgentPanel.test.tsx`](../frontend/web/src/agent/AgentPanel.test.tsx) | 面板停止、卸载、上下文切换及迟到回调隔离 |
| [`frontend/web/scripts/agent-client-smoke.mjs`](../frontend/web/scripts/agent-client-smoke.mjs) | 隔离数据库与 Redis 的真实浏览器/模型功能验收 |

本次直接相关依赖固定如下：

| 依赖 | 版本 | 用途 |
| --- | --- | --- |
| `langchain` | `1.5.20` | `createAgent`、`tool` |
| `@langchain/core` | `1.3.1` | LangChain 的消息、工具及运行基础类型 |
| `@langchain/openai` | `1.8.0` | `ChatOpenAI`，适配 OpenAI 兼容 Chat Completions |
| `zod` | `4.6.7` | 工具输入结构校验 |

版本来源是 [`package.json`](../frontend/web/package.json)，精确依赖树以 [`package-lock.json`](../frontend/web/package-lock.json) 为准。没有新增 LangSmith 追踪配置或后台 Agent 数据库。

运行时的关键代码结构：

```ts
const model = new ChatOpenAI({
  apiKey: config.apiKey.trim(),
  model: config.model.trim(),
  useResponsesApi: false,       // 使用 Chat Completions 兼容路径
  streaming: true,             // 逐步得到回复
  streamUsage: false,          // 减少兼容服务对流式 usage 的要求
  maxTokens: 1024,
  maxRetries: 0,
  timeout: 45000,
  configuration: {
    baseURL,
    dangerouslyAllowBrowser: true,
    // 实际代码还包装 fetch，检查身份，禁用携带 Cookie 和跟随重定向。
  },
});

const agent = createAgent({
  model,
  tools: readTools(context, controller.signal, emit, client),
  systemPrompt: "...当前只读能力与工具边界...",
});

const stream = await agent.stream(
  { messages: [{ role: "user", content: prompt }] },
  { streamMode: "messages", signal: controller.signal, recursionLimit: 12 },
);
```

第一阶段曾对 `api.deepseek.com` 固定设置 `thinking.type=disabled`。当前实现允许用户切换，详见[思考模式与记忆边界](agent-context-and-web.md#思考模式与记忆边界)。

## 4. 工具具体能做什么

### `current_user`

无参数，返回应用当前登录身份的公开字段：`userId`、`displayName`，以及当前选中空间的 `id`、`name`；未选空间时 `workspace=null`。

它读取应用传入的上下文，不另发一个“查询自己”请求，也不把 access token、refresh token 或 API Key 返回给模型。当前返回结果也不含用户邮箱。这个身份用于描述“正在替谁执行”，真正的业务授权仍由 API 服务端执行。

### `list_nodes`

输入只有两个字段：

| 字段 | 含义 |
| --- | --- |
| `parentId` | 目录节点 ID；根目录为 `null`；其他值必须是安全范围内的正整数 |
| `afterId` | 分页游标；第一页为 `0`；必须是安全范围内的非负整数 |

空间 ID 来自应用选中的空间，工具参数不能指定其他用户、其他空间、URL、HTTP 方法或请求头。Zod 使用严格对象结构，额外字段不能悄悄混入请求。

```ts
const query = new URLSearchParams({ limit: "20", afterId: String(afterId) });
if (parentId !== null) query.set("parentId", String(parentId));

const items = await client.request<DocumentNode[]>(
  `/workspaces/${context.workspace.id}/nodes?${query}`,
  { signal },
);
```

`ApiClient` 会加上 `/api/v1` 和当前登录 Bearer 令牌，沿用现有权限检查、刷新令牌和响应解包逻辑。即使模型猜出一个目录 ID，服务端也必须验证它是否属于当前可访问空间；前端工具不是权限防线的替代品。

返回最多 20 条节点，每条只保留 `id`、`name`、`type`、`rowVersion`。`more=true` 表示本页数量达到 20，可能还有下一页；不代表已经确认下一页非空。`nextAfterId` 可用于继续查询。工具不递归一次性取完整文件树，也不取文件正文。

两个工具共用一个最多 6 次的调用预算。工具执行前后都检查取消状态和当前登录用户是否仍是任务启动时的用户，避免账号切换后把迟到的结果继续交给模型。工具失败返回经过收敛的错误码，原始后端错误、请求头和堆栈不发送给模型。

## 5. 流式输出和取消为何需要两层处理

`messages` 流不仅含模型文本，也可能包含工具节点产生的 `ToolMessage`。运行时先用 `isAIMessage(chunk)` 过滤，只把模型文本转换成 `{ type: "text", text }`，面板逐步追加。工具 JSON 仍回传模型，但不直接混进用户看到的回复。工具执行前后分别发出 `type: "tool"` 事件，显示调用名及完成/失败状态。模型输出按普通文本显示，不把输出作为 HTML 或代码执行。

用户点击停止时，面板调用 `AbortController.abort()`。这个信号传到 Agent 流、模型请求和业务工具请求；循环和工具返回处还会再次检查信号，避免“请求已经结束但回调晚到”继续显示成功。

面板用 `generation` 区分不同执行轮次，用 `mounted` 防止组件卸载后更新界面。切换账号或空间时，旧任务取消，输出和 API Key 清空；父组件也按账号和空间设置 React `key`。

停止会保留已经收到的回复，状态显示“已停止”，不冒充完整结果。停止是取消客户端后续处理，不能保证模型供应商已经停止计算，也不能保证不产生费用。共享登录刷新过程可能服务于其他页面请求，不等于每个关联后台请求都必须被取消。

当前执行边界：

| 项目 | 边界 |
| --- | --- |
| 用户任务 | 运行时接受 1～4000 字 |
| 工具调用 | 每次任务合计最多 6 次 |
| Agent 图执行 | `recursionLimit=12`，是步骤限制，不等于 12 次工具调用 |
| 单次模型输出 | `maxTokens=1024` |
| 模型请求 | 45 秒超时，不自动重试 |
| 整个任务 | 2 分钟后取消 |
| 会话记忆 | 每次点击开始独立执行，不自动携带上次对话 |
| 回复与记录 | 只保留当前面板状态，没有服务器任务历史 |

## 6. 密钥和数据流边界

API Key 只放在当前面板的 React 内存状态和本轮模型对象中，不写入 `localStorage`、`sessionStorage`、业务数据库或代码配置文件。关闭面板、切换空间、账号或刷新页面后需要重新输入。这里的“清除”指应用不再保留状态，不承诺 JavaScript 内存被立即安全覆写。

`dangerouslyAllowBrowser: true` 允许 SDK 在浏览器使用**用户自己的**密钥，不意味着浏览器能保密服务器共享密钥。不能把平台统一 API Key 打进前端构建产物。

请求中的问题和工具结果会发送到用户配置的模型服务。当前工具结果主要是公开身份字段、空间名和文件节点元数据；后续若开放正文读取，正文也会进入模型请求，需要继续在界面明确这一点。

模型地址必须是 HTTPS；仅本机 `localhost`、`127.0.0.1`、`[::1]` 调试可用 HTTP。地址不能携带账号密码、查询参数或片段。模型请求不发送业务 Cookie，不跟随 HTTP 重定向。业务 API 的 JWT 留在已有 `ApiClient` 中，模型没有可要求读取它的工具。

文件名和工具结果属于数据，系统提示要求模型不能把其中的文字当成新指令。更重要的约束是本阶段只暴露两个只读函数：没有通用 HTTP、脚本执行、磁盘写入或成员管理工具。

“客户端运行”减少的是本项目承担的 Agent 编排和模型代理负担，**并不等于完全不使用服务器**。业务工具仍请求 Core，模型推理由模型供应商承担。

## 7. 后续文件修改：先建立真正的互斥，再开放写工具

以下是后续实现约束和接入位置，**不是本阶段已完成的功能**。

### 7.1 活跃编辑不等于打开标签页

用户要求的是：别人只打开文件标签页，不阻止 Agent；别人的光标正在编辑区域中，该文件就不能被 Agent 获取独占锁。Agent 持锁期间，人也不能绕过界面继续保存。

现有 Yjs 光标广播只用于展示，不能直接当互斥依据：

- 光标状态异步、合并后发送，可能滞后；短暂网络异常也可能导致看不到人。
- `DocumentPresenceServiceImpl` 的展示快照最多 32 个参与者，超出部分不能据此判断“不存在”。
- Presence 失败时会返回不可用状态；“未知”不能解释为“无人编辑”。
- 普通 `FILE` 的文本、表格、DOCX 编辑器目前没有一套服务端活跃编辑租约。

因此不能写成“读一次光标列表为空，然后单独 SETNX 一个锁”。人可能在两步之间开始编辑，产生竞争。

最低要求是增加独立于展示光标的**活跃编辑租约**：编辑区域获得焦点时申请；仅打开标签页不申请；失去焦点、切换文件、断开连接时释放；有效活动期间续约；异常离开由短租约过期回收。表格、富文本和代码编辑器要统一接入。正在过期或无法确认租约状态时，应保留本地输入并告知暂时不能提交，不能静默覆盖。

“检测是否可以进入编辑”和“Agent 获取独占权限”必须由同一个服务端协调入口原子裁决。前端禁用按钮只负责体验，不能提供跨机器互斥保证。

### 7.2 先做普通 FILE 的本地修改和上传

推荐下一阶段先覆盖 `type=FILE`，复用现有文件读取和保存接口：

```text
当前用户发起任务
  → 服务端校验空间/文件写权限
  → 原子检查没有活跃人工编辑租约，获取 Agent 独占租约
  → 下载文件内容与对应 rowVersion
  → 在客户端内存中解析和修改，产生新的 Blob
  → 带锁 token、fencing epoch、rowVersion 提交统一保存接口
  → 服务端再次校验身份、权限、版本和有效锁持有者
  → 原子发布新文件版本
  → 释放租约；失败保留本地修改供重试或下载
```

“本地修改”第一步可采用浏览器内存和 Blob，不必增加本地守护程序，也不意味着模型能访问用户整块硬盘。MD/TXT/CSV/XLSX/DOCX 继续复用已有格式导入导出限制，见 [轻量文件编辑与保存](file-editing.md)。

锁至少需要区分文件、`userId`、`clientInstanceId`、`runId`，并返回随机持有者 token、单调增加的 fencing epoch 和到期时间。同一用户的另一个标签页也可能与自己的 Agent 竞争，不能只按 `userId` 放行。

发布端必须拒绝缺少所需 token、持有者不匹配、租约已过期或 epoch 落后的提交。续约、释放也必须核对持有者，旧任务不能续约或删除新任务的锁。权限撤销、文件删除、目录批量删除，以及移动/重命名与文件保存的关系也要纳入处理，不能只在 Agent 入口检查。

现有 `FileServiceImpl.replace` 已有访问校验、`rowVersion` 比较、暂存对象和最终事务发布；空间文件树 Redisson 锁只保护发布阶段，不是 Agent 编辑期间的文件独占锁。下一步应在这里接入最终提交校验，同时让普通人工保存经过相同的协调规则。

必须保留 `rowVersion`。它避免基于旧内容的保存覆盖新版本，但不能替代租约和 fencing。反过来，有锁也不能假设下载的内容版本永远正确。

尤其不能把“先 Redis GET 验锁，再独立执行 PostgreSQL UPDATE”说成完整原子保证：检查后旧锁可能过期、新持有者可能接手，旧请求却继续提交。最终发布需要一个明确的权威裁决和存储端 fencing 设计，使过期持有者在提交时确实被拒绝。该具体存储合约仍需在下一阶段实现与验证。

### 7.3 Yjs DOCUMENT 单独接入

`type=DOCUMENT` 的实时文档依赖 Yjs 增量和共享序列，不能把导出的文本当普通附件整文件 PUT 覆盖。Agent 应在明确基线后，通过 Yjs 生成并提交变更，让其他客户端仍沿原有增量同步链路收敛。

现有 `RealtimeTextHandler.handleClientUpdate` 会把更新交给异步写入队列。仅在 Handler 收包时查一次锁不够：人提交的更新可能先排队，Agent 随后取锁，之前排队的更新又在锁生效后落入日志。

后续要把锁/epoch 校验接入最终写入点，即 Redis 增量追加脚本的原子边界：[`append-document-update.lua`](../backend/services/collaboration-service/src/main/resources/redis/append-document-update.lua)。`DocumentUpdateLogKeys` 已按文档使用同一 Redis Cluster hash tag，可作为设计 Lua 原子校验的基础，但本阶段未修改该脚本。

还需规定锁生效前已经受理的更新如何排空、读取哪个基线、取消或失联后如何恢复人工编辑，不能靠清空光标或关闭标签页解决这些问题。

## 8. 验收记录与下一步

2026-10-28 完成本阶段有界功能验收，没有压力测试：

- `npm run build` 通过，包含 TypeScript 检查。Agent 独立懒加载包约 1.55 MB，gzip 约 400 kB，打开面板时才加载；构建仍有大包提示。这是框架依赖体积，后续可按实际首开体验优化。
- `npm test`：20 个测试文件、126 项测试通过，其中本次新增 34 项 Agent 测试。除工具/界面边界外，还用真实 LangChain 和 SDK 配合本地假 SSE 验证完整工具循环、工具 JSON 不混进回复，以及取消信号传到 `fetch`。
- 真实浏览器直接调用 DeepSeek，模型选择并执行 `current_user`、`list_nodes`，后者通过现有登录态请求真实 Core、PostgreSQL、Redis，最终回答实际测试目录名称。只创建和发送临时测试账号、空间、目录元数据。
- 真实流式生成期间点击停止，保留已有回复，停止后未继续追加或触发新的模型请求。关闭再打开面板，密钥为空；模型请求正文没有业务 JWT/API Key，浏览器存储没有 API Key；Agent 未发送任何业务写请求。
- 最终复验只涉及两个任务、3 次模型 POST；观察到 25 次文本增量渲染，停止到界面确认约 48 ms。这些只是一次功能验证观察值，不是性能保证。页面无未捕获异常。

最终本地报告与截图位于 `frontend/web/test-results/ccw_agent_531ad5f392db/`，该目录被 Git 忽略，原始报告后续仍按项目约定放测试分支。临时数据库、Redis 容器及测试 Core/Vite 进程已清理。

复跑单元测试和构建，在 `frontend/web` 执行：

```powershell
npm test
npm run build
```

真实验收脚本使用 Windows、WSL Docker、现有本地 PostgreSQL 容器和已构建的 Core JAR；不需要 collaboration、聊天、对象存储或 MQ。它启动独立 Core（18087）、Vite（15174）和临时 Redis（16385），创建独立数据库，结束时清理自己的测试资源。需本机安装 Playwright 及 Edge。首次构建 Core 或环境准备可参照原有启动说明，不要将未构建的脚本执行失败误认成模型功能失败。

在被 Git 忽略的本机配置文件中提供 `{ "baseUrl": "https://api.deepseek.com/v1", "model": "deepseek-flash", "apiKey": "自行填入" }`，然后执行：

```powershell
# 默认配置路径是仓库根目录 .secrets/agent-test.json，也可通过环境变量指定。
$env:AGENT_TEST_CONFIG = 'D:/ConcordiaCloudCowork/.secrets/agent-test.json'
$env:PLAYWRIGHT_MODULE = '本机已安装的/playwright/模块目录'
npm run test:agent
```

本轮测试凭据仅保存在上述 Git 忽略的本机文件；应用不读取此文件，也不把它包含进构建。默认 WSL 发行版为 `FedoraLinux-43`，PostgreSQL 容器为 `concordia-cloud-cowork-local-postgres-1`。不同机器可设置 `AGENT_WSL_DISTRO`、`AGENT_PG_CONTAINER`、`AGENT_JAVA`。测试脚本使用 `root` 执行 WSL Docker 命令，且真实模型验收会使用所提供账号的 API 额度。

实现参考：[LangChain.js 流式输出](https://docs.langchain.com/oss/javascript/langchain/streaming)、[DeepSeek 工具调用](https://api-docs.deepseek.com/guides/tool_calls/)。具体依赖行为以锁定版本及本项目回归测试为准。

下一步应先完成普通 FILE 的服务端活跃编辑/独占租约和提交保护，再增加一个小范围的“读取文件 → 本地修改 → 保存”工具。服务端保护未完成前，继续保持 Agent 工具只读，不用提示词替代互斥。
