# Agent 联网、任务中途压缩与渐进式跨会话记忆

2026-12-13 更新。实现均在浏览器，继续使用 LangGraph、现有 MCP SDK 和 IndexedDB，不增加服务器进程。

12 月 11 日的双账号云端验收有独立的[测试记录、截图与部署回执](testing/README.md#2026-12-11agent-渐进记忆原生图片与云端真实用户验收)。下文保留各阶段记录的原始范围。

## 思考模式与记忆边界

在输入框下方点击「思考」切换，默认关闭。设置跟随当前浏览器中的登录账号。任务执行中开关锁定，下一次发送前可再调整。点击「思考内容」查看模型公开返回的文字。若模型只返回答案，页面会说明该轮没有可展示的思考内容。点击「工具执行记录」再展开单个工具，可以在最终回答到达前查看该次调用的实际结果。

「设置 → 思考模式协议」默认自动识别服务地址。经过中转时，按服务支持的参数手动选择。API 地址填写基础地址，由 SDK 拼接接口路径。

| 接入方式 | 开关与可见内容 |
| --- | --- |
| [OpenAI Responses](https://developers.openai.com/api/docs/guides/reasoning) | 开启时请求 `reasoning.effort=medium` 和 `summary=auto`，关闭时请求 `none`。官方可见内容为模型支持的摘要。请求设置 `store: false`。 |
| [Chat Completions](https://developers.openai.com/api/reference/resources/chat) | 其他地址默认走此路径，使用 `reasoning_effort`。兼容服务返回的 `reasoning_content`、`reasoning`、`reasoning_details` 或正文开头的 `<think>` 均与回答分开。 |
| 兼容扩展 | 适配 [DeepSeek](https://api-docs.deepseek.com/guides/thinking_mode/) 的 `thinking.type`、[DashScope](https://www.alibabacloud.com/help/en/model-studio/deep-thinking) 的 `enable_thinking` 和 [OpenRouter](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens) 的 `reasoning.enabled`。还可手动选模板参数或「仅展示」。 |

模型能否关闭推理由服务端决定。服务在开始输出前明确拒绝开关参数时，客户端提示用户并去掉该参数重试一次。网络中断、内容被截断或业务工具失败不会触发这种重试。

1. **当前任务**由 [reasoning.ts](../frontend/web/src/agent/reasoning.ts) 处理流式事件。需要续接时，按仍保留的工具调用配回服务要求的字段，计入当前上下文预算。Responses 的加密数据由 SDK 原样续接，不会拿来展示。
2. **本机回看**在任务结束时将可见内容写到 IndexedDB 的 `displayThinking` 字段，每轮最多保留前 32768 个字符。删除会话即删除该字段。界面使用 `conversation()`，供模型使用的 `turns()` 剔除这个字段，引用快照和历史图片索引也不会携带它。
3. **压缩**仍按原来的预算与分组边界进行。当前任务压缩只抽取助手正文和工具调用的编号、名字及参数，保留工具结果。历史整理和任务压缩都使用独立的模型请求，关闭思考，不注册业务工具，不回放当前任务的推理字段。压缩后的引用依旧可以凭索引按需读取工具原文。

## 联网究竟是谁完成的

模型负责决定搜索什么，工具负责实际发起网络请求。普通聊天补全并不等于联网搜索，不能凭模型品牌判断已经查过互联网。

当前项目调用 OpenAI 兼容的 Chat Completions 或 Responses，未启用供应商的托管搜索。调研时 DeepSeek 官方已提供独立的 `POST /v1/tools/search`、`POST /v1/tools/fetch`，以及另行配置的 Web Tools。它们需要显式接入，不能把 DeepSeek 网页端的联网按钮等同于我们的调用方式。[DeepSeek Search/Fetch](https://api-docs.deepseek.com/guides/search/)

常见方案有三种：模型供应商托管搜索、客户端调用独立搜索 API、通过 MCP 接入搜索工具。本项目选择第三种，复用已完成的协议、认证、分页和取消逻辑。模型只需支持工具调用，换模型不需要重写搜索。

设置 → 扩展能力 → **接入联网搜索（Exa）**：

```text
浏览器发现 web_search_exa / web_fetch_exa 的实际 Schema
→ 模型调用 list_mcp_tools 查看参数
→ call_mcp_tool 执行搜索，得到来源 URL 和摘要
→ 按需读取网页正文
→ 回答附来源链接
```

预设只开放搜索与网页读取，地址为 `https://mcp.exa.ai/mcp?tools=web_search_exa,web_fetch_exa`。官方提供限额的免 Key 搜索/读取试用，具体额度和服务可用性不由项目保证。也可配置用户自己的 Tavily 或其他搜索 MCP。[Exa 官方说明](https://exa.ai/docs/get-started/exa-mcp)、[Tavily MCP](https://docs.tavily.com/documentation/mcp)

只有点击接入才启用；MCP 配置仍沿用当前面板生命周期。搜索查询发给外部服务，结果发给用户配置的模型。不会自动把 Concordia JWT、模型 Key 或整段私有会话传给搜索服务。外部网页、MCP 说明与结果作为不可信资料，不能变成操作授权。网络、CORS 或额度失败必须如实显示，不伪造联网结果。

## 谁触发压缩，谁执行压缩

**程序触发，模型生成摘要，程序校验和替换请求。** 用户的业务工具不负责压缩；也不依赖模型自行发现“快满了”再调用工具。

1. 新任务开始：`SessionMemory.compact()` 检查未摘要历史和引用。达到 24000 个序列化字符，或用户勾选整理时，调用同一配置模型生成历史摘要及引用去留决定。
2. 每次 `call_model` 前：`TaskContext.prepare()` 估算系统提示、工具 Schema、历史、引用和本轮消息的输入预算。窗口默认 32768 tokens，设置可按实际模型修改；预留输出上限及 20% 余量。
3. 估算接近预算时：先整理历史，再整理本任务较旧的完整工具交换。尽量保留最近交换；仍太大时继续收缩。始终保留当前用户请求。
4. 供应商仍明确报上下文超限时：识别 LangChain `ContextOverflowError` 或供应商上下文错误，再强制整理并只重试**该次模型请求一次**。不会重跑已完成的创建、保存、邀请等工具。认证、限流、超时和网络错误不进入此恢复流程。
5. 无法缩小或摘要无效：明确停止，保留原记录和草稿，不无限重试。

```mermaid
flowchart LR
  A[用户任务] --> B[开始前整理历史]
  B --> C[检查下一次模型请求预算]
  C -->|接近上限| D[模型生成工作摘要]
  D --> E[校验后替换旧请求正文]
  E --> F[请求业务模型]
  C -->|预算足够| F
  F --> G[执行工具并保存原始结果]
  G --> C
  F --> H[最终回答]
```

算法使用保守估算，不是精确 tokenizer；实际 token 数和图片开销随模型而异。工具 Schema 与系统提示被纳入估算，输出也预留空间；不把字符阈值当作模型真实窗口。

工作摘要按有序片段生成，全部片段成功后才推进本任务压缩位置。切分在完整的 assistant/tool 交换边界，不留下孤立的工具结果。工具调用及结果仍完整保存在图的记录与 IndexedDB，只改变下一次发给模型的投影。摘要请求不绑定工具，专用流标签防止摘要 JSON 出现在用户的正常流式回答里。摘要也会消耗模型请求额度。[LangGraph 的摘要与消息管理说明](https://docs.langchain.com/oss/javascript/langgraph/add-memory)

图片原字节现已单独保存到 IndexedDB 的 `images` store；历史文字中只有图片 ID、来源与校验值，不保存 Base64。空间 `read_image` 和标准 MCP `image` 返回都使用这条链路；音频等其他附件仍仅在面板内存中保留。旧版本的 `[本轮附件]` 占位没有原始字节，不能补回过去未保存的图片。

原生图片参与工作摘要时，仍通过真正的 `image_url` 内容块传给模型，不把 Base64 塞进摘要文本。图片被摘要后留下模型观察到的信息，不能保证摘要无损；但原 Blob 和索引不被压缩，模型需要精确视觉细节时可重新加载原图。

任何工具刚返回、模型尚未看到的最后一组结果都不能先被工作摘要折叠，保护范围不只限于记忆工具。真实测试曾发现 MCP Schema 刚读到就被摘要删掉，模型于是反复发现工具。现在先让模型看到新结果；若固定开销加这组结果仍装不下，就明确停止。MCP 发现也改为两级：空 `query` 只给名称与短说明，指定工具名称才给完整 Schema。

尚未筛选的浏览页会暂时保留完整工具交换，不放入工作摘要，避免“先压缩进摘要、后丢弃原文”仍留下无用信息。已选引用的原文片段在当前任务内保留，直到达到预算后由工作摘要承接；刚返回、模型尚未看到的页不能提前压缩。未选细节和消息目录可在下一步折叠为收据。如果仅一页读取和固定工具定义就超过窗口，会明确提示减少读取条数或工具配置，不假装压缩成功。

## 跨会话：先浏览，再选择，再展开

### 第一层：每次最多 5 轮问答概要

```ts
read_session_history({ sessionId, cursor: null, limit: 5 });
```

返回 `readId`、`records` 和 `nextCursor`。一条 record 对应一轮用户任务：问题片段、最终回答片段、任务状态、工具名称及简单结果状态。问题最多 700 字符、回答最多 1200 字符；截断会明确标记。默认不展开工具参数和完整输出，不能将概要当作已经读完全部原文。

游标存于目标会话的 `historyCursors`，后续请求的 `browsePositions` 始终提供下一页位置。当前运行中的来源任务不参与分页。

### 第二层：筛选并移除无用读取

```ts
select_session_context({ sessionId, readId, turnIds: ["有用的轮次ID"], reason: "需要沿用保存约定" });
// 本页全部无用：
select_session_context({ sessionId, readId, turnIds: [], reason: "与当前任务无关" });
```

程序核对账号、来源白名单、已浏览轮次和批次。引用只能传 ID，不能伪造原文。选中轮次的完整问答与工具消息保存为本地 `turnSnapshot`；下一次模型请求只携带其概要及来源索引。

筛选后该页读取正文整体替换为短收据：有用部分通过引用提供，无用部分不再占据当前模型上下文。翻到新页时也会自动折叠上一页未选浏览内容，防止模型漏掉显式“丢弃”操作。旧工具调用/结果的配对 ID 保留；IndexedDB 里的原始审计记录不删除。

### 第三层：按索引查看原始细节

```ts
read_session_details({ referenceId }); // 最多 5 条消息索引，不展开工具正文
read_session_details({ referenceId, messageId, offset: 0 }); // 读取某条原文，最多 8000 字符
// 根据 nextOffset 继续同一条原文
```

消息索引包含角色、消息 ID、工具名称/调用 ID 和原文长度。指定 messageId 后才能得到完整的提问、回答、工具调用参数或工具返回，长内容明确分段。已选引用的各页正文在当前任务内保留，到预算时再摘要，不能把“请求下一页”当作已把上一页的信息总结进上下文。真实模型测试发现，过早改成收据会让模型忘掉前页内容，甚至误报“原文没有返回”。未选细节和消息目录仍可折叠，原始审计记录及索引一直保留。

未选入的候选也可在已浏览后以 `sessionId + turnId` 查看细节，便于决定要不要选。已经选入的同一轮，无论用 `referenceId` 还是 `sessionId + turnId` 都归一到保存的引用；只传 `messageId` 时也只在当前用户、当前会话已选且仍授权的引用内查找，不会全库搜索其他用户记录。当前任务已被压缩的操作可按 `currentSessionId/currentTurnId` 查看原始记录，无需重做工具。

已选消息也支持 `sessionId + messageId`、省略 `turnId`。所有显式提供的来源和轮次都必须与引用一致，不能因消息 ID 命中而忽略冲突的来源。取消来源勾选后，这些定位方式同样返回 `HISTORY_UNAVAILABLE`。

## 压缩不会丢失引用的查找入口

引用可以是 `original`、`summary`、`dropped`：分别携带问答概要、模型摘要、只携带索引。三种状态的 `referenceIndex` 都保留 `referenceId`、来源会话/轮次、状态、原因和简短定位信息。

`summary` 状态只发送摘要及定位索引，不再重复附带原始问答概要。索引的短预览是找回依据，不是整轮问答或完整工具输出。

因此，`drop` 是折叠正文，不是删除引用快照；模型以后仍可调用 `read_session_details(referenceId)` 恢复原文。源会话删除后也能从快照读取。只有用户主动移除引用或清理本机数据才删除这个入口；取消勾选来源后，不再向模型暴露该来源的索引，也不允许工具读取。

限制：最多 8 个已允许来源、16 轮引用、4 MiB 本地快照。旧版逐条消息引用兼容读取；新引用按轮次去重。新增字段均可选，无需破坏旧 IndexedDB。跨设备同步、向量检索与自动恢复业务执行不属于本次范围。

## 代码与复验

- `frontend/web/src/agent/context.ts`：每次请求前预算、工作摘要和供应商错误识别。
- `memory.ts` / `memoryViews.ts` / `history.ts`：概要、筛选、按需细节、来源索引、持久化。
- `graph.ts` / `runtime.ts`：接入检查和一次恢复，保持正常流式输出与取消。
- `webSearch.ts` / `AgentExtensions.tsx`：搜索预设与使用入口。

单元与运行时回归：`npm test`。浏览器回归：`npm run test:agent-context`，可设置 `PLAYWRIGHT_MODULE`、`AGENT_CHROMIUM`。`LIVE_WEB_SEARCH=1` 额外调用真实 Exa 搜索/网页读取，只发送公共测试问题。

浏览器测试的 React、LangGraph、IndexedDB、引用和压缩状态是真实代码；模型响应为可控 SSE 测试替身，方便断言无用资料确实消失、超限只重试一次、摘要不串入回答。该脚本不是付费模型自主规划或后端部署验收，不做压测。报告和截图输出到忽略目录 `frontend/web/test-results/agent-context-browser/`。

### 2026-12-11 的真实 API 验收

另有两份 **无 mock** 的实际浏览器验收，不能与上述可控回归混称：

- `npm run test:agent-context-real`：实际模型、已部署业务 API、Exa MCP、流式停止、文件锁/保存、Skill、跨账号边界及文本记忆。
- `npm run test:agent-exploration-real`：实际模型、官方 Playwright MCP、本地合成 PNG 输入、原生图片传输、长任务压缩、5+5+1 轮概要筛选、刷新及删除来源后的文本恢复、摘要减少披露、图片持久化边界。PNG 是测试输入，没有 OCR、含答案的 DOM、伪造模型结果或工具输出。

初次探索确认：MCP 原生识图可用，默认 32K 配置下看图后连续读长文、经历三次工作摘要仍答对测试中的图形与审计编号；文本引用可在摘要化/移出正文后通过索引恢复。当时发现的空间图片直读、历史原图持久化缺口，已在后续实现并真实复验，见下节。16K 小窗口首次暴露反复发现工具的问题；修正后小窗口仍可能不足，不能承诺任何窗口都可完成整个任务。曾出现真实模型非法 JSON 和计数错误，原报告保留，不以最终通过覆盖失败记录。

复跑前准备 Node、Edge/Chromium、Playwright 和独立安装的 `@playwright/mcp@0.0.87`，在忽略文件 `.secrets/agent-test.json` 配置 `{baseUrl,model,apiKey}`。需模型支持工具调用；视觉项还需真正支持图片输入。模型 Key 不提交版本库。

```powershell
cd frontend/web
$env:PLAYWRIGHT_MODULE = '本机/playwright-core模块目录'
$env:AGENT_CHROMIUM = '本机/msedge.exe'
$env:PLAYWRIGHT_MCP_CLI = '本机/@playwright/mcp/cli.js'
$env:AGENT_REAL_API_TARGET = 'https://自己的测试后端'
$env:AGENT_REAL_RUN_ID = '独立的英文数字测试编号'
$env:AGENT_REAL_REQUEST_LIMIT = '220' # 最大请求尝试数，不是 token 或账单上限
$env:AGENT_REAL_CLEANUP = '1'
npm run test:agent-exploration-real
```

实际注册独立账号、创建合成数据空间并消耗模型额度；默认本地端口 15188/15189/15190。失败可用同一编号继续未通过项，报告累计保留旧失败；已清理的完成运行不会重复执行。脚本的 `AGENT_REAL_FOLLOWUP` 是本次定位修复复验入口，普通复跑无需设置。官方截图工具只返回文件路径时不能视为图片输入；本次复验不传 `filename`，实际确认其返回 `image` 块。

报告及请求证据位于 `frontend/web/test-results/agent-context-real-20261211-a/ACCEPTANCE.md` 和 `frontend/web/test-results/agent-exploration-real-20261211-b/ACCEPTANCE.md`；此目录被 Git 忽略，测试归档仍需单独提交到测试分支。本轮未发布线上前端。

## 空间图片与历史原图：2026-12-11 后续实现

先在 Agent 设置中勾选“模型支持图片输入（空间、历史与 MCP 原图）”，使用确实支持原生图片的模型。这里没有 OCR，也没有让另一个视觉服务把图片描述成文字再交给模型。

```mermaid
flowchart TD
  A[模型查目录] --> B[read_image 指定一个节点]
  B --> C[Core 按当前用户校验空间成员及文件版本]
  C --> D[浏览器取得原始字节并校验格式/大小]
  D --> E[IndexedDB images 保存原 Blob]
  E --> F[工具返回索引和一个 image_url 图片块]
  F --> G[模型直接观察像素]
  E --> H[文字历史只记录图片元数据]
  H --> I[压缩/刷新/引用原文折叠]
  I --> J[图片索引依然可查]
  J --> K[read_history_image 按需恢复一张原图]
  K --> G
```

### 两个工具

```ts
read_image({ nodeId: 123, expectedRevision: null });
// 同现有只读正文接口的权限边界：当前选定空间，不能由模型切换 workspaceId。
// /read/nodes 校验成员与节点；/files/{id}/content 校验 rowVersion 和 maxBytes。

read_history_image({ imageId: null, referenceId: null, offset: 0 });
// 每页最多5条图片索引，无图片字节。
read_history_image({ imageId: "已返回的图片ID", referenceId: null, offset: 0 });
// 仅恢复这一张原图；可指定 referenceId 进一步限制来源。
```

空间读取不拿编辑锁，先用目录确定真实节点。`expectedRevision` 不匹配时返回版本变化，不能把不同版本当作同一张图片。图片关闭时返回 `VISION_DISABLED`，不会为了猜图而下载文件。

`buildContext()` 仅追加图片目录总数、最多5个近期索引与按需读取方法。历史概要、工具文字原文、引用 keep/summarize/drop 都不自动加载像素。当前任务中已经明确读取的图片可以暂留工作上下文，到预算时摘要；后续重新看图必须走图片读取工具。长目录用 `read_history_image(imageId=null, offset=...)` 翻页。

### 对象与存储

`HistoryMessage.images` 是可选元数据数组，兼容旧消息：

| 字段 | 用途 |
| --- | --- |
| `id` | 本地图片稳定 ID，供工具恢复，不是对象 URL |
| `name` | 当时文件名或 MCP 工具附件名，仅作说明 |
| `mimeType` | 根据实际文件签名确定的 PNG/JPEG/WebP/GIF 格式 |
| `bytes` | 原始文件大小，不是 Base64 字符数 |
| `width`、`height` | 浏览器验证图片可解码后得到的尺寸 |
| `sha256` | 原字节 SHA-256，同账号内去重及验收核对用 |
| `sourceSessionId`、`sourceTurnId` | 最初取得图片的会话、轮次；恢复不伪造新的来源 |

IndexedDB 升到 v2，保留原有 `sessions`、`turns`，新增 `images`。一条图片存储记录包含 `id`、`ownerId`、原始 `blob`、`bytes`、`sha256`、`sessionIds`。`sessionIds` 表示哪些会话仍持有原图或选中的引用，不是给模型看的权限凭据。不同账号不共用去重记录。

图片不重新编码或缩放：模型请求中的 Base64 解码后与原始 Blob 字节相同。只在本轮真正读取时临时生成 Base64，避免永久把大串二进制文本塞入聊天记录。

### 引用、权限与回收

- 当前会话自己的原图可直接恢复；其他会话的图片必须先勾选来源，再把对应轮次选入引用。仅知道图片 ID 不足以读取。
- 选入引用时在同一个 IndexedDB 事务中保留图片引用；删除来源会话只移除它持有的关系，其他已选引用仍能恢复图片。
- `drop` 只折叠发给模型的正文，原图仍保留。取消来源授权后，读取工具拒绝，但不会偷偷物理删除用户的引用。
- 恢复外来图片后，其来源仍是原会话。不能借“它已经出现在当前会话历史里”绕过后续来源撤销。
- 用户移除最后一个引用、且原始会话也已删除后，Blob 自动回收。若其他会话仍引用相同图像，则继续保留。
- 这是用户本机已取得的历史快照。文件在服务器删除后仍可看当时的图片；这不意味着能跳过服务器权限读取新版本。清理浏览器站点数据会丢失本机历史，尚无跨设备图片同步。

历史界面的“查看原图”按钮同样按需加载，不在页面打开时批量解码所有图片。已删除的来源会话，只要仍有引用，仍会出现在来源选择中，允许撤销后再次勾选。

### 限额与实际复验

单张最多5MiB、2000万像素；每个本机账号最多64MiB、256个不同原图。超限会拒绝，不静默用缩略图冒充原图，也不主动删除仍被引用的图片。SVG/PDF/Office 不在此原生图片工具的转换范围；GIF 的动态呈现由模型供应商决定。

`npm run test:agent-images-real` 使用与前述真实脚本相同的私有配置、浏览器环境变量。默认端口15191/15192/15193，100次模型请求尝试上限；测试自动创建并清理专用数据。报告在 `frontend/web/test-results/agent-images-real-20261211-images-a/ACCEPTANCE.md`。

实际14类检查通过，15次页面任务、47次真实模型请求，包含3次历史摘要和2次任务工作摘要。重点验证了：

1. 空间原图和 MCP 截图都以真正图片块到达模型，原始字节哈希一致。
2. 引用与压缩只发送索引，不把两张图全部加载；恢复第一张时请求中只有第一张。
3. 压缩→删除来源会话→删除服务器原文件→刷新→恢复，仍取得完全相同的原图并回答视觉问题。
4. 长任务发生两次工作摘要后，再次通过稳定 ID 取得原像素。
5. 未选来源、取消授权、第二个真实账号读取第一账号的私有空间/本机图片都被拒绝。
6. 移除最后引用后释放 Blob；使用真实既有聊天记录验证 IndexedDB v1→v2 升级保持原文不变。

另外补了去重来源的针对性复验：同一张原图既由当前会话取得、又从另一个会话引入时，Blob继续去重，但两条来源索引都保留；指定 `referenceId` 仍准确恢复，不能被当前会话的同图索引覆盖。该轮4次页面任务、12次真实模型请求，通过后也已清理，记录位于 `frontend/web/test-results/agent-images-real-20261211-images-dedup/`。

上述首轮图像题只使用 PNG；JPEG/WebP/GIF 已在下面的追加验收中实际发送给模型。64MiB总配额未通过填满存储的方式耗尽测试。没有 mock、没有并发压测，也没有部署云端新前端。

### 追加边界验收与修正（2026-12-11）

本轮两次运行，共27次页面任务、63次真实模型HTTP请求（含1次主动取消）。使用当前本地前端、已部署的真实业务API、实际DeepSeek图片输入；不拦截替换模型响应。目录、工具参数、原始请求与实际图片哈希一起核对，不能只依据助手的文字回答。

- PNG/JPEG/WebP/静态GIF逐一读取、识别并验证原字节SHA-256；声明MIME为`application/octet-stream`的真实PNG，也按字节识别为PNG。
- 图片目录6项按5+1分页，不发送像素。一次模型回答把5项说成4项，因此工具新增`returnedCount`，补测中模型准确报告5、1、6。该字段减少模型计数负担，不保证所有模型永不出现口误。
- 损坏图片与伪装PNG的SVG原来都返回`READ_FAILED`，实际模型无法解释原因。现使用明确的`INVALID_IMAGE_DATA`与`UNSUPPORTED_IMAGE_FORMAT`；失败后同一任务仍可继续读取另一张有效图片。
- 预期版本不匹配立即返回`READ_VERSION_CHANGED`，不下载旧图片。
- A原图→B选择并读取→C选择B的查看记录，经过压缩、删除A/B、刷新，C仍恢复同一原图。取消B来源授权后不能读取，重新勾选已删除来源后可恢复。原图来源仍是A，C选中的快照来源是B，这两个定位字段不混用。
- 用户在看图后的流式回复中停止任务，已成功记录的原图与`cancelled`状态保留；刷新后再次按ID读取，字节一致。

另修正尺寸检查时机：`imageHeaders.ts`在像素解码前读取PNG IHDR、JPEG SOF、GIF逻辑画布与WebP容器尺寸，拒绝超限或不完整头部；浏览器之后仍要验证整个文件是否可解码，并再次核对实际尺寸。原始字节不修改、不压缩。

这些图片错误只暴露本地定义的安全提示：`INVALID_IMAGE_DATA`、`UNSUPPORTED_IMAGE_FORMAT`、`IMAGE_TOO_LARGE`、`IMAGE_DIMENSIONS_TOO_LARGE`、`IMAGE_HISTORY_FULL`。未知后端/供应商错误仍不直接展示内部信息。

存储上限使用真实浏览器IndexedDB补测：独立测试库保存256张1像素PNG，总计22,528字节，第257张不同图片被拒；重复图片仍复用原Blob；原256张保留；清理后能继续保存。该项直接调用生产存储代码，没有伪造模型/工具返回，但也不把它算作真实模型页面任务。空文件、超过5MiB的输入和四类超尺寸头部同样用真实浏览器模块检查；超尺寸PNG还经真实业务上传与Agent任务确认被拒。

复跑新增检查：

```powershell
# 模型密钥仍放忽略的 .secrets/agent-test.json；Playwright与浏览器配置同上。
$env:AGENT_REAL_RUN_ID = 'unique-images-boundary-id'
$env:AGENT_REAL_BOUNDARIES = '1'
$env:AGENT_REAL_CASES = 'boundary|cleanup'
npm run test:agent-images-real
```

记录及截图位于`frontend/web/test-results/agent-images-real-20261211-images-boundary/`与`agent-images-real-20261211-images-limits/`；初次失败证据保留。两轮专用空间已归档，测试文件删除，本地测试图片引用清理。当前验收仅覆盖这一模型与桌面Edge环境，不等于所有供应商、动画帧或移动端都已验收。
