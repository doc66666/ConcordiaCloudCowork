# 客户端 Agent：多会话、原文引用与上下文整理

实现日期：2026-11-17。基于已有的显式 LangGraph 状态图，所有存储、工具执行和上下文组装仍在浏览器，不新增服务器、接口或运行时依赖。`fake-indexeddb` 仅是测试依赖。

## 从界面开始使用

1. 登录并打开“空间助手”。当前空间第一次打开时自动建立一个本地会话；输入任务后，以第一条任务前 48 个字符作为标题。
2. 同一会话继续输入会携带旧记录；“新建会话”建立独立历史。“当前会话”下拉框切换当前空间内的会话。
3. 在新会话展开“引用其他会话”，勾选本账号的来源会话。可以跨空间引用历史资料，但当前业务操作仍以当前空间和服务端权限为准。
4. 输入例如：“参考已引用的文件保存设计，继续完善失败恢复；保留其中有关草稿的原始约定。”模型先读取来源，再选择需要持续参考的消息。
5. 展开“会话资料”，查看每轮原始消息、工具调用与结果，以及引用的来源、原因、原文和当前保留方式。
6. 勾选“下次执行前整理历史与引用”，下一次任务开始前由模型整理历史并判断引用去留；较长历史自动触发。

API Key 仍只在面板内存中。刷新后需要重新填写；业务 JWT 沿用现有应用逻辑，不写入 Agent 历史。关闭页面后，已落盘的历史可恢复；刷新不会自动续跑工具、保存请求或文件租约。未保存的文件 Blob/草稿不由此功能持久化，仍需下载。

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
| Session | `references` | 原文引用快照，保留来源会话、来源任务、原始消息及其身份与时间 |
| Session | `summary / summarizedThrough` | 派生摘要，以及已经处理到哪一轮；原始 turns 不删除 |
| Turn | `id / sessionId / ownerId / createdAt` | 任务归属与顺序 |
| Turn | `status` | `running/completed/cancelled/failed/interrupted`；completed 仅代表循环结束，业务是否成功仍看工具结果 |
| Turn | `messages / partialAnswer` | 已完整返回的公开消息，以及中断时已收到的流式文本 |
| Message | `id / role / content / createdAt` | 原消息 ID、作者身份、内容与时间，不保存模型隐藏思考 |
| Message | `toolCalls / toolCallId / name` | 调用参数与结果之间的关系，便于复核真实执行依据 |
| Reference | `id / sourceSessionId / sourceTitle / sourceWorkspaceId` | 引用 ID 与来源标识，源会话删除后仍能看快照 |
| Reference | `sourceTurnId / sourceTurnStatus / message` | 来源任务与状态、完整原始消息快照；失败的历史不能误标为成功 |
| Reference | `reason / selectedAt` | 为什么选择、何时选择 |
| Reference | `mode / summary` | `original` 原文、`summary` 派生摘要、`dropped` 不再携带；原始 message 始终保留 |

每次完整模型响应、每个工具结果都等待 IndexedDB 提交后再推进。流式部分按约 750ms 节流记录，结束/取消时再保存最终状态；意外断电或立即关页可能丢失尚未提交的最后一小段流式字符。写入排队且使用快照，防止较早的流式写覆盖后来的工具结果。存储失败会报错停止，不会伪装成保存成功。

会话以浏览器 origin 隔离，因此 `localhost` 和 `127.0.0.1`、不同端口属于不同存储。应用再按 `ownerId` 检查所有读取、修改和删除。没有跨设备同步或云备份；清理浏览器站点数据、隐私模式结束、存储回收均可能删除本地历史。这里不是加密保险箱，用户主动在消息里输入的内容会作为历史保存。

## 两个工具与数据流

实现在 [memory.ts](../frontend/web/src/agent/memory.ts)。来源会话在本次首次读取时固定一个已结束任务的快照，避免分页过程中另一页的新写入改变游标；当前正在运行的任务暂不读取。

```mermaid
flowchart TD
    U[用户选择来源会话 A] --> A[本轮允许读取的来源白名单]
    B[会话 B 调用模型] --> R[read_session_history]
    A --> R
    R --> D[IndexedDB 原始记录：分页返回]
    D --> M[模型选择消息 ID]
    M --> S[select_session_context]
    S --> V[验证身份、白名单、已读范围和预算]
    V --> P[保存原文快照及来源到 B]
    P --> C[buildContext 组装下一次请求]
    C --> B
```

读取工具：

```ts
read_session_history({ sessionId: "来源会话ID", cursor: null, limit: 12 });
// 返回 records: [{messageId, turnId, turnStatus, role, createdAt,
//                 name?, toolCallId?, text, offset, totalLength}]
// 以及 source title/workspaceId、nextCursor 和本次 readId。
```

首次 `cursor=null`，后续传返回的 `nextCursor`。单页最多 12 条、12000 个正文字符。超长消息分段且明确标注长度与偏移；只有本轮按范围完整读过的消息才能被选择，不会把模型没读到的尾部偷偷加入引用。工具调用消息的原始 content 和结构化 toolCalls 一同提供；结果保留关联调用 ID。

选择工具：

```ts
select_session_context({
  sessionId: "来源会话ID",
  messageIds: ["原始消息ID"],
  reason: "后续实现需要遵守失败保留草稿的约定"
});
```

模型只能提供 ID 和原因，不能提供改写后的历史。程序核对本轮已读记录，从原始快照复制，不依赖模型重述；按来源会话与原消息 ID 去重。已有引用再次选择会恢复为原文形式。

第一步工具输出本来就会进入上下文；第二步的价值是决定后续持续携带哪些记录。选择成功后，已处理的探索性读取输出在后续模型请求里缩成回执，保留原 tool_call_id 与配对关系，避免原文重复占位。数据库里的原始读取结果不改。再次读取会得到新的 readId，不会误认为是以前已处理的结果。

## 怎么接入 LangGraph

[graph.ts](../frontend/web/src/agent/graph.ts) 仍是 `call_model → execute_tools → call_model / finish`，没有增加业务无关的大量节点。增加两个运行时回调：

```ts
buildContext(messages); // 每次调用模型前：历史资料 + 当前引用 + 本任务消息
await record(messages); // 完整模型响应、每个工具结果持久化
```

[runtime.ts](../frontend/web/src/agent/runtime.ts) 在进入图前加载当前会话、创建当前任务记录，按需压缩历史，然后把两个记忆工具与已有业务工具一起绑定。已有调用上限、取消信号、登录身份检查、文件锁、版本校验、失败不自动重试规则保持生效。

旧会话记录及其他会话的原始角色被放入明确标注的历史资料块，**不当作新指令，也不把旧工具调用作为当前协议消息重新执行**。系统指令要求旧文件版本、权限和租约重新核实；当前业务接口仍做真正的授权校验。引用来源不被升级为 system 指令。

没有接入 LangGraph checkpointer 来恢复中途执行的位置；这是有意的：恢复会话知识与自动恢复业务动作是不同能力。本版恢复的是对话资料，刷新后由用户提出新的任务，绝不自动重放保存/邀请等写操作。

## 压缩与引用去留

最近未摘要的历史加活跃引用达到约 24000 个 JSON 字符，或用户勾选主动整理时，在新任务进入图之前压缩。字符阈值是与供应商无关的保守预算，不是精确 token 计数。

压缩器使用同一个已配置模型，但没有任何工具；在图外消费流，JSON 结果不显示为普通回答。分批传入旧摘要、未处理记录和引用；单个较长任务继续切成有序片段，**不会截掉原文尾部就宣称已处理整个任务**。仅最后一段完成才推进该任务的摘要进度。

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

程序校验 JSON、长度、真实引用 ID 和重复项；未指定的引用保持原样。`keep` 携带原文，`summarize` 携带摘要与来源，`drop` 移出后续上下文，但全部原文仍在本地可查。无效输出或模型请求失败不应用未经确认的决定；已经完成的前序批次保留。上下文仍超上限时明确停止，不静默删除原始资料继续写业务。

模型摘要有可能不准确，不能承诺完全消除噪音；此实现让关键依据仍能回到具体原文。取消一个来源或移除引用不会“抹掉”已经进入自己会话回答/摘要中的知识，只控制后续直接引用与工具读取范围。

边界：一次最多允许 8 个来源会话，引用快照总计最多 16 条 / 24000 个原文字符（包括已经移出的快照），超限需在界面移除旧引用。历史摘要最多 6000 字符，单条引用摘要最多 1200。每次最终组装的上下文约 110000 JSON 字符兜底，当前任务自身过大时提示拆分。原有两分钟任务上限也包含压缩时间；整理历史会产生额外模型调用费用。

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
