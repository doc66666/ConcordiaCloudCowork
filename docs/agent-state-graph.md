# 客户端 Agent：显式 LangGraph 状态图

2026-11-25 增量：[MCP 与 Skills](agent-extensions.md) 复用此图，通过四个通用 MCP 工具按需读取定义和调用多服务，不逐个绑定外部工具。`load_skill/list_skills/read_skill_file/list_mcp_tools/read_mcp_result/mcp_resource` 为只读；`call_mcp_tool/install_skill/manage_skill` 保守地按写工具串行执行。它们占用同一工具预算，未新增独立循环或执行恢复机制。

2026-11-17：在 `agent` 分支将 `createAgent()` 替换为项目自己定义的 `StateGraph`。Agent 仍运行在浏览器，现有文件工具、业务接口、模型配置与界面继续使用。直接依赖固定为 `@langchain/langgraph@1.5.3`；保留 `@langchain/openai` 和 `@langchain/core`，移除高层 `langchain` 包。

## 1. 这一版的图

```mermaid
flowchart TD
    S([START]) --> M[call_model：调用模型]
    M -->|有工具调用且未超预算| T[execute_tools：依次处理工具]
    T -->|工具结果写回 messages| M
    M -->|无工具调用| F[finish：结束检查]
    M -->|本批工具调用超过剩余预算| F
    F -->|正常完成| E([END])
    F -->|工具预算耗尽| X[抛出明确错误]
```

模型负责选择工具与生成参数；我们写的图负责何时调用模型、哪些调用允许执行、结果怎样进入下一轮。原本依赖 `createAgent()` 的隐式循环，现在可以在 [graph.ts](../frontend/web/src/agent/graph.ts) 直接看到：

```ts
return new StateGraph(WorkspaceAgentState)
  .addNode("call_model", callModel)
  .addNode("execute_tools", executeTools)
  .addNode("finish", finish)
  .addEdge(START, "call_model")
  .addConditionalEdges("call_model", state =>
    state.status === "running" ? "execute_tools" : "finish",
    ["execute_tools", "finish"])
  .addEdge("execute_tools", "call_model")
  .addEdge("finish", END)
  .compile();
```

节点函数返回要更新的字段；条件边读取更新后的状态选择下一节点。`compile()` 得到运行时可 `stream()` 的图。[官方 MessagesAnnotation 说明](https://reference.langchain.com/javascript/langchain-langgraph/index/MessagesAnnotation)

## 2. 状态字段：当前只有四个

| 字段 | 内容 | 更新方式与用途 |
|---|---|---|
| `messages` | 用户消息、模型消息、工具结果 | 使用 `MessagesAnnotation` 的消息 reducer，节点返回新消息时合并历史，而非清空先前上下文 |
| `modelCalls` | 本任务已经正常返回的模型调用数 | 每次模型返回后加一；最多 18 次，另有图步骤上限兜底 |
| `toolCalls` | 已处理的工具调用数，包括未知工具、参数错误和被拒绝的额外写调用 | 工具节点处理完一批后更新；使用当前配置的总预算，模型返回新一批时先检查整体是否超预算 |
| `status` | `running`、`completed`、`tool_limit` | 控制条件边。无工具调用进入 completed；超预算进入 tool_limit 并由 finish 报错 |

计数采用“节点返回新总数”的 reducer，不能再把新总数相加。`messages` 的 reducer 才负责合并消息。

身份/当前空间来自应用复制出的任务上下文。创建空间不会切换本轮绑定空间，用户需从侧栏选择新空间再开始任务。API Key、JWT、租约 token、原件 Blob 与修改草稿不放进模型可见图状态；当前模型配置含 Key 按账号保存在本机浏览器，JWT仍只在内存，租约只在工具闭包。后续增量已实现[IndexedDB 多会话历史、原文引用与上下文整理](agent-memory.md)：恢复的是会话资料，不自动重放未完成业务动作；仍不使用 checkpointer 恢复中途执行位置。

`completed` 仅表示模型循环正常结束，不表示所有业务动作都成功；业务成功仍依据工具响应，失败步骤应由模型明确报告。

## 3. 三个节点分别做什么

**call_model：** 检查取消/身份，调用绑定工具的模型，把响应追加到 messages。`RunnableConfig` 显式传给模型，保证浏览器里的流式回调和取消信号能继续传递。非法 JSON、缺失/重复的本批调用 ID 直接中止，防止执行半批后才发现协议错误。

**execute_tools：** 根据工具白名单查找函数，调用 `tool.invoke(args, config)`，让 Zod 在业务动作前校验参数。返回的 `ToolMessage.tool_call_id` 对应模型提出的调用 ID；下一轮模型凭它知道哪项调用得到什么结果。这里只返回精简工具结果，不把原始异常、认证头或工具 JSON 混进界面回答。

所有工具串行处理。每轮模型输出最多执行一个写工具，后续写调用返回 `TOOL_BUSY`，让模型读到第一个结果后再决定下一步；不执行预先猜测 ID 的连续写链。模型侧 `parallel_tool_calls: false` 是提示，执行端仍强制此规则。`current_user/list_nodes/read_session_history` 及本文开头列出的扩展读取工具为只读；选择引用属于本地写工具，外部 MCP 工具调用统一按可能写入处理。

未知工具返回 `UNKNOWN_TOOL`，不合 schema 的参数返回 `INVALID_TOOL_ARGUMENTS`，模型可在下一轮纠正。这些调用也消耗预算；不能用无限错误调用绕过上限。若模型整批请求已超剩余预算，本批一个也不执行；用完工具预算后，仍允许模型生成最终回答。

**finish：** 检查任务是否仍有效；正常结束到 END，预算耗尽则抛应用自有的明确错误。没有增加一个额外模型调用来“总结”，避免给正常任务多添一次延迟和成本。

## 4. 以文件修改为例

```text
用户：把 notes.md 的标题改成“项目说明”并保存
call_model → 提出 open_file_for_edit
execute_tools → 取得独占许可、下载正文 → ToolMessage
call_model → 根据真实正文提出 write_file
execute_tools → 修改浏览器中的草稿 → ToolMessage
call_model → 提出 save_file
execute_tools → 带版本/许可上传，确认保存后释放 → ToolMessage
call_model → 根据保存结果回答 → finish → END
```

打开、写草稿、保存仍由 [fileTools.ts](../frontend/web/src/agent/fileTools.ts) 完成；图没有重写文件租约或业务授权。普通文件、DOCX/XLSX 基础内容的限制见[业务工具说明](agent-business-tools.md)。

## 5. 失败和取消不伪装成正常图节点

取消、两分钟总超时、身份改变、失去文件许可、写入结果不确定，都可以从任意节点中断。实际路径是抛错/AbortSignal → [runtime.ts](../frontend/web/src/agent/runtime.ts) 的 catch/finally，不承诺中断后还能执行 finish 节点。

`finally` 仍调用文件工具清理；释放许可使用独立的有界请求，取消后的草稿/清理提示仍能回到面板。已经成功的业务写入不会因停止自动回滚。图不自动重试写入、不重新执行失败批次；模型 SDK 重试仍设为零。

面板默认 32 次工具、300 秒任务预算，可调整为 1～256 次、30～1800 秒；未传工具预算的程序调用保留 16 次。图步骤上限为 `maxToolCalls * 2 + 8`，模型调用上限为 `max(18, maxToolCalls + 2)`。单次模型请求仍受自己的超时配置约束。图步骤数不等于工具次数：一个工具节点可能处理多个只读调用；预算分别限制。MCP 图片仅在本轮模型请求中保留，文本和图片分别计体积，历史保留文本及工具附件元数据。

## 6. 本轮验证

5 个 Agent 测试文件 **83 项通过**，包含真实 LangGraph 调度与 OpenAI SDK 对模拟 SSE 的解析、业务接口替身，以及现有面板/工具/Office 转换回归。TypeScript 检查和 Vite 生产构建通过；构建仍提示部分依赖分块超过 500kB。

新增/扩展验证：直接回答、工具回传与流式输出、未知工具与错误参数纠正、整批超预算不执行首个写入、错误调用计数、16 次工具后可正常收尾、重复 ID/非法 JSON 拒绝、执行间身份切换停止、全文改写保存释放，以及既有取消和不确定保存停止路径。

这轮没有调用真实模型供应商、没有启动后端完整旅程或压测；2026-10-28 的真实联调记录保留原版本边界，不冒充迁移后的新验收。

复跑：在 `frontend/web` 执行 `npm ci`，再执行以下命令：

```text
npm test -- --maxWorkers=2 src/agent/runtime.test.ts src/agent/fileTools.test.ts src/agent/businessTools.test.ts src/agent/AgentPanel.test.tsx src/agent/officeFiles.test.ts
npm run build
```

阅读顺序：先看本文状态图 → `graph.ts` 的状态与边 → `runtime.ts` 的模型、stream 和清理 → [多会话记忆实现](agent-memory.md) → 按需要读具体业务工具。上面的 83 项是状态图初次迁移记录；新增记忆后的验收范围与结果见记忆文档。持久执行检查点与人工审核节点尚未实现。
