# 客户端 Agent：多会话、原文引用与上下文整理

最初实现：2026-11-17；本轮更新：2026-12-11。最新完整流程见 [联网、任务中途压缩与渐进式记忆](agent-context-and-web.md)。基于已有的显式 LangGraph 状态图，所有存储、工具执行和上下文组装仍在浏览器，不新增服务器、接口或运行时依赖。`fake-indexeddb` 仅是测试依赖。

## 从界面开始使用

1. 登录并打开“空间助手”。当前空间第一次打开时自动建立一个本地会话；输入任务后，以第一条任务前 48 个字符作为标题。
2. 同一会话继续输入会携带旧记录；“新建会话”建立独立历史。“当前会话”下拉框切换当前空间内的会话。
3. 在新会话展开“引用其他会话”，勾选本账号的来源会话。可以跨空间引用历史资料，但当前业务操作仍以当前空间和服务端权限为准。
4. 输入例如：“参考已引用的文件保存设计，继续完善失败恢复；保留其中有关草稿的原始约定。”模型先读取来源，再选择需要持续参考的消息。
5. 展开“会话资料”，查看每轮原始消息、工具调用与结果，以及引用的来源、原因、原文和当前保留方式。
6. 勾选“下次执行前整理历史与引用”，下一次任务开始前由模型整理历史并判断引用去留；较长历史自动触发。

模型配置在浏览器 localStorage 中按用户保存，新会话与刷新沿用；MCP 凭据仅在当前面板内存中。业务 JWT 不写入 Agent 历史。历史与文件草稿分别存储在本机；刷新后可以恢复资料，但不会自动续跑业务操作。

## 存在哪里，保存了什么

数据库名：`concordia-agent-history-v1`，使用原生 IndexedDB，版本 1。见 [history.ts](../frontend/web/src/agent/history.ts)。每次操作打开事务并在完成后关闭连接，不额外引入数据库服务或 SQLite/WASM。

| 对象仓库 | 主键 / 索引 | 数据 |
|---|---|---|
| `sessions` | `id` / `ownerId` | 所属用户与空间、标题、时间、用户允许访问的来源会话、引用快照、上下文摘要、摘要进度 |
| `turns` | `id` / `sessionId` | 一次用户任务中的消息、工具调用与结果、执行状态、未结束的流式回复 |

核心字段：

| 对象 | 字段 | 作用 |
|---|---|---|
| Session | `id / ownerId / workspaceId` | 会话标识、归属账号、当前任务空间；身份来自应用，不接受模型传入用户 ID |
| Session | `title / createdAt / updatedAt` | 展示、排序 |
| Session | `allowedSessionIds` | 用户在界面明确选择的来源白名单，工具不能越界读取 |
| Session | `references / historyCursors` | 原文引用快照，以及每个来源下一页的浏览位置 |
| Session | `summary / summarizedThrough` | 派生摘要，以及已经处理到哪一轮；原始 turns 不删除 |
| Turn | `id / sessionId / ownerId / createdAt` | 任务归属与顺序 |
| Turn | `status` | `running/completed/cancelled/failed/interrupted`；completed 仅代表循环结束，业务是否成功仍看工具结果 |
| Turn | `messages / partialAnswer` | 已完整返回的公开消息，以及中断时已收到的流式文本 |
| Message | `id / role / content / createdAt` | 原消息 ID、作者身份、内容与时间，不保存模型隐藏思考 |
| Message | `toolCalls / toolCallId / name` | 调用参数与结果之间的关系，便于复核真实执行依据 |
| Reference | `id / sourceSessionId / sourceTitle / sourceWorkspaceId` | 引用 ID 与来源标识，源会话删除后仍能看快照 |
| Reference | `sourceTurnId / sourceTurnStatus / message / turnSnapshot` | 来源任务与状态、兼容旧消息快照、新版完整轮次快照；失败历史不能误标为成功 |
| Reference | `reason / selectedAt` | 为什么选择、何时选择 |
| Reference | `mode / summary` | `original` 概要、`summary` 派生摘要、`dropped` 仅索引；原文快照始终保留 |

每次完整模型响应、每个工具结果都等待 IndexedDB 提交后再推进。流式部分按约 750ms 节流记录，结束/取消时再保存最终状态；意外断电或立即关页可能丢失尚未提交的最后一小段流式字符。写入排队且使用快照，防止较早的流式写覆盖后来的工具结果。存储失败会报错停止，不会伪装成保存成功。

会话以浏览器 origin 隔离，因此 `localhost` 和 `127.0.0.1`、不同端口属于不同存储。应用再按 `ownerId` 检查所有读取、修改和删除。没有跨设备同步或云备份；清理浏览器站点数据、隐私模式结束、存储回收均可能删除本地历史。这里不是加密保险箱，用户主动在消息里输入的内容会作为历史保存。

## 三个工具与渐进披露

实现在 [memory.ts](../frontend/web/src/agent/memory.ts)。来源会话在本次首次读取时固定一个已结束任务的快照，避免分页过程中另一页的新写入改变游标；当前正在运行的任务暂不读取。

```mermaid
flowchart TD
    U[用户选择来源会话 A] --> A[本轮允许读取的来源白名单]
    B[会话 B 调用模型] --> R[read_session_history]
    A --> R
    R --> D[IndexedDB：每页最多5轮问答概要]
    D --> M[模型选择有用轮次 ID]
    M --> S[select_session_context]
    S --> V[验证身份、白名单、已读范围和预算]
    V --> P[保存原文快照及来源到 B]
    P --> C[buildContext 组装下一次请求]
    C --> B
    C --> I[持久保留来源索引]
    I --> T[read_session_details 按需展开原始输出]
```

```ts
// 1. 一页最多5轮问答概要，隐藏工具底层输出
read_session_history({ sessionId, cursor: null, limit: 5 });
// 2. 挑选有用轮次，空数组表示整页无用
select_session_context({ sessionId, readId, turnIds: [turnId], reason: "需要沿用约定" });
// 3. 先列最多5条消息索引，再按消息ID展开原始输出
read_session_details({ referenceId });
read_session_details({ referenceId, messageId, offset: 0 });
```

选择后，已选轮次的完整快照保存在本机；模型上下文先携带问答概要和索引，无用浏览正文折叠为短收据。每次细节读取最多8000字符，使用返回的nextOffset继续；已选引用的原文片段保留到当前任务的预算压缩，避免读下一页时忘掉上一页。原始工具调用和结果的ID仍能配对。压缩后索引始终保留，可以随时恢复原文。

翻页会移出上一页未选的正文，下一页位置保存于`historyCursors`。已选内容不会因翻页丢失；`turnSnapshot`保存原始问答及工具细节，源会话删除后仍可核实。旧版消息引用兼容，但新引用以轮次去重。

## 怎么接入 LangGraph

[graph.ts](../frontend/web/src/agent/graph.ts) 仍是 `call_model → execute_tools → call_model / finish`，没有增加业务无关的大量节点。运行时回调：

```ts
await prepareContext(messages, overhead, force); // 每次模型请求前预算检查，必要时压缩
buildContext(messages); // 资料投影：概要、引用索引、当前工作上下文
await record(messages); // 完整模型响应、每个工具结果持久化
```

[runtime.ts](../frontend/web/src/agent/runtime.ts) 在进入图前加载当前会话、创建当前任务记录，按需压缩历史，然后把三个记忆工具与已有业务工具一起绑定。已有调用上限、取消信号、登录身份检查、文件锁、版本校验、失败不自动重试规则保持生效。

旧会话记录及其他会话的原始角色被放入明确标注的历史资料块，**不当作新指令，也不把旧工具调用作为当前协议消息重新执行**。系统指令要求旧文件版本、权限和租约重新核实；当前业务接口仍做真正的授权校验。引用来源不被升级为 system 指令。

没有接入 LangGraph checkpointer 来恢复中途执行的位置；这是有意的：恢复会话知识与自动恢复业务动作是不同能力。本版恢复的是对话资料，刷新后由用户提出新的任务，绝不自动重放保存/邀请等写操作。

## 压缩与引用去留

最近未摘要的历史加活跃引用达到约 24000 个 JSON 字符，或用户勾选主动整理时，在新任务进入图之前整理历史；每次模型调用前另有本任务预算检查和中途压缩。字符阈值是与供应商无关的保守预算，不是精确 token 计数。

压缩器使用同一个已配置模型，但没有任何工具；使用独立摘要流标签，JSON 不显示为普通回答。分批传入旧摘要、未处理记录和引用；单个较长任务继续切成有序片段，**不会截掉原文尾部就宣称已处理整个任务**。仅最后一段完成才推进该任务的摘要进度。

模型返回：

```json
{
  "summary": "用户约束、已确认结果及未完成事项",
  "references": [
    {"id": "ref-1", "action": "keep", "summary": ""},
    {"id": "ref-2", "action": "summarize", "summary": "相关背景"},
    {"id": "ref-3", "action": "drop", "summary": ""}
  ]
}
```

程序校验 JSON、长度、真实引用 ID 和重复项；未指定的引用保持原样。`keep` 携带问答概要（旧版消息引用仍携带消息），`summarize` 携带摘要，`drop` 折叠正文；三者始终保留来源索引，全部原文仍在本地可按需恢复。无效输出或模型请求失败不应用未经确认的决定；已经完成的前序批次保留。上下文仍超上限时明确停止，不静默删除原始资料继续写业务。

模型摘要有可能不准确，不能承诺完全消除噪音；此实现让关键依据仍能回到具体原文。取消一个来源或移除引用不会“抹掉”已经进入自己会话回答/摘要中的知识，只控制后续直接引用与工具读取范围。

边界：最多8个来源会话、16轮引用、4MiB本地快照。历史摘要最多6000字符，引用摘要最多1200。模型窗口默认32768 tokens，可按实际配置；预留输出和20%余量，估算不等于精确计数。明确上下文超限时至多强制整理并重试该次模型请求一次，不重放工具。任务默认300秒，可配置30～1800秒，包含摘要时间与额外模型费用。

2026-12-11 真实复验补充：摘要引用不再重复注入原问答概要；`messageId` 可结合可选的 `sessionId/turnId` 定位，但显式来源必须一致，且仍须已选入、未撤销授权。后续已将空间图片与标准 MCP 图片的原始 Blob 保存到独立 IndexedDB `images` store，消息/引用只存图片 ID、来源及元数据；模型使用 `read_history_image` 按需恢复一张原图，列表每次最多5项。文字与图片都已验证“压缩→刷新→删除来源会话”后恢复；图片额外验证了服务器原文件删除后原字节仍完全相同。旧版本仅有附件占位的图片不能追溯补回。限额、授权和回收细节见[空间图片与历史原图](agent-context-and-web.md#空间图片与历史原图2026-12-11-后续实现)。

## 并发、退出和恢复

同一账号、同一会话使用 Web Locks：`concordia:agent:{ownerId}:{sessionId}`。另一个标签页抢不到锁时立即报错；不同会话可以分别运行。浏览器关闭会释放锁。新任务开始后，把旧的 `running` 记录标成 `interrupted`，记录结果不确定，不自动恢复旧工具。

前端在执行中禁止切换、删除会话或修改引用；删除/引用管理本身也取同一把锁，避免另一页正运行时改写其状态。账号或空间切换沿用旧的 AbortController/generation 防护，晚到的响应不会写到新界面。保存仍归属于原会话账号。

需要现代浏览器与 HTTPS/localhost 的 Web Locks 支持。存储失败、锁不可用、登录身份变化都会明确报错。

## 验证与复跑

2026-11-17 后续真实验收：完整浏览器页面注册、登录和创建空间，连接真实 Core/PostgreSQL/Redis 与配置中的 `deepseek-flash`，没有注入假身份或替换模型响应。6 组检查通过，5 次用户任务共 8 次真实模型请求（含一次上下文整理）。模型自主读取并选择相关用户原文、排除无关午餐记录，刷新后不重复读取来源也能继续回答，真实压缩后保留原文及来源。没有发现需要修改业务代码的问题。

低开销复跑：在已安装 Playwright/Chromium、已有 Core JAR 和 WSL PostgreSQL 的环境中，沿用忽略文件 `.secrets/agent-test.json` 的 `{baseUrl,model,apiKey}`，配置 `PLAYWRIGHT_MODULE` 和可选的 `AGENT_CHROMIUM` 后执行 `npm run test:agent-memory-real`。脚本使用独立端口 18089/15180/16387、独立测试数据库、96 MiB Redis 容器与最大 320 MiB Java 堆；模型请求最多放行 14 次，只发送合成测试材料。测试结束清理专用资源，保留共享服务。没有运行压测。

真实模型验收记录和 6 张原始截图单独保存在 [backend/testing-agent-memory-real-20261117](https://github.com/doc66666/ConcordiaCloudCowork/blob/ff0e8d1091548b1537424d258cdc77f7547f7739/docs/testing/results/agent-memory-real-2026-11-17/README.md)。本次没有拿到完整 usage 数据，记录实际请求次数，不估算账单金额。下面是此前可控模拟模型的回归结果，两个验证范围分别保留。

2026-11-17：Agent 8 个测试文件 **102 项通过**，TypeScript 与 Vite 生产构建通过。已有大依赖分块提示仍存在。没有压测，没有调用真实模型供应商，没有改后端业务。

```powershell
cd frontend/web
npm ci
npm test -- --maxWorkers=2 src/agent
npm run build
```

浏览器测试脚本 [agent-memory-browser.mjs](../frontend/web/scripts/agent-memory-browser.mjs) 使用真实 React、LangGraph、原生 IndexedDB 和 Web Locks，OpenAI 兼容接口由确定性的 SSE fixture 提供。使用独立端口、临时浏览器上下文、测试用户身份，既不读取实际密钥，也不启动后端数据库。

```powershell
$env:PLAYWRIGHT_MODULE='本机已安装的/playwright或playwright-core模块目录'
# 如果使用本机现有 Chromium，可显式指定；否则用 Playwright 默认浏览器。
$env:AGENT_CHROMIUM='本机/chrome.exe'
node scripts/agent-memory-browser.mjs
```

原生浏览器验证通过五个场景：来源会话落盘、第二会话实际读原文并选择、刷新恢复而不恢复密钥、压缩移出引用且保留原文、两个标签页互斥运行。报告与截图生成在被忽略的 `frontend/web/test-results/agent-memory-browser/`；版本归档与构建日志单独放在 [backend/testing-agent-memory-20261117](https://github.com/doc66666/ConcordiaCloudCowork/blob/fb7dc2420df9442ee4f5a66eda8f586ae387250c/docs/testing/results/agent-memory-2026-11-17/README.md)，不混入功能分支。

模拟供应商验证的是编排、传输和存储正确性，不证明每一种真实模型都会选出最好的历史或摘要。真实模型仍须支持 OpenAI 兼容工具调用及浏览器跨域访问。

阅读路线：[状态图](agent-state-graph.md) → 本文 → `history.ts` 存储与锁 → `memory.ts` 两个工具/压缩/组装 → `runtime.ts` 生命周期 → `AgentSessions.tsx` 界面；业务操作继续看[业务工具](agent-business-tools.md)。
