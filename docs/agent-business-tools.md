# 客户端 Agent：创建、邀请与文件管理

2026-11-17：运行循环已迁移为项目显式定义的 LangGraph 状态图，工具能力继续复用。节点、状态字段、执行边界和本轮验证见[状态图说明](agent-state-graph.md)。下文阶段历史中的 LangChain.js 指原先的高层 `createAgent()` 实现。

本轮接在[文件锁与客户端下载保存](agent-file-editing.md)之后。没有新增 Agent 后端、数据库表、业务接口或依赖；浏览器中的 LangChain.js 循环复用当前用户登录身份和 Core API。

## 使用示例

打开顶部“空间助手”，配置支持工具调用的 OpenAI 兼容模型，输入明确任务：

- `在当前空间根目录创建“项目资料”文件夹，在里面写一个项目介绍.md，介绍目标、架构和启动步骤。`
- `创建“实习演示”空间。`（创建后从侧栏选择，再开始该空间里的任务）
- `邀请 alice@example.com 加入当前空间，角色为查看者。`
- `将根目录中的草稿.txt 重命名为说明.txt，然后移动到资料文件夹。`
- `将 readme.md 中的“草稿”改为“正式版”，保存后重命名为项目说明.md。`

创建空间后，当前任务仍绑定用户原先选中的空间。页面侧栏刷新，但不自动切换任务目标；要继续新空间工作，先在侧栏打开它。目录树批量读取、无锁正文读取和编辑前重读见[空间读取工具](agent-workspace-reading.md)。

## 工具和真实接口

路径省略 `/api/v1`。`w` 来自任务上下文，不接受模型指定用户或任意空间。

| 工具 | 参数 | 复用接口 |
| --- | --- | --- |
| create_workspace | name、description（可为 null） | POST `/workspaces` |
| create_folder | name、parentId（null 为根目录） | POST `/workspaces/{w}/nodes`，固定 type=FOLDER |
| create_document | name、parentId、content | multipart POST `/workspaces/{w}/files` |
| invite_member | email、role | POST `/workspaces/{w}/invitations` |
| rename_node | nodeId、rowVersion、name | PATCH `/workspaces/{w}/nodes/{id}/name` |
| move_node | nodeId、rowVersion、targetParentId | PATCH `/workspaces/{w}/nodes/{id}/parent` |

节点结果包含 id、workspaceId、name、type、parentId、rowVersion 和成功标记。邀请只返回 invitationId、status 和说明，不暴露邀请 token。

create_document 将完整正文转为 UTF-8 Blob 上传，创建普通 FILE，支持 md/markdown/txt/csv。它不是 Yjs DOCUMENT，不覆盖同名文件；修改已有文件仍用 open_file_for_edit → replace_file_text → save_file。

邀请对象必须已注册，角色仅开放 EDITOR/VIEWER，要求用户明确指定，固定 24 小时有效。服务端检查所有者/管理员权限。创建成功后沿用原有聊天异步投递，不代表已送达或对方已接受。

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as 浏览器Agent
    participant M as 模型API
    participant C as Core API
    U->>A: 建文件夹并写文档
    A->>M: 任务及工具定义
    M-->>A: create_folder
    A->>C: 当前用户身份POST nodes
    C-->>A: 权限校验、创建后返回ID
    A->>M: 文件夹结果
    M-->>A: create_document(父ID,正文)
    A->>A: 文本校验与Blob
    A->>C: multipart上传
    C-->>A: 文件存储完成、返回节点版本
    A->>A: 刷新目录与标签
    A->>M: 成功结果
    M-->>U: 完成说明
```

## 并发与失败边界

- 写工具统一串行，包括原有文件编辑工具。模型并行发起多个写工具时，后者收到 TOOL_BUSY，不发请求，防止创建空间与旧空间取锁交叉。
- 每任务最多创建一个空间。打开过已有文件后不允许创建/切换任务空间，确保续约、保存和释放指向原文件。
- 移动/重命名直接使用已读取的 rowVersion，不自动刷新版本重试覆盖他人修改；现有 AGENT 锁仍由服务端拦截。保存释放锁后可操作元数据。
- 单任务内相同工具、空间和参数的成功调用复用回执，不重复请求。这不是跨任务、跨刷新持久幂等。
- 请求已发出后出现断网、超时或 5xx，可能已经落库。本轮停止后续工具并提示刷新核对，禁止自动重复创建或邀请。明确的 4xx 业务拒绝返回错误。
- 多步骤不是一个事务。停止或失败不撤销已经完成的步骤；发送请求后取消也可能已生效，不能声称“全部撤销”。

权限、同名冲突、目标目录、子树合法性、版本与锁继续由后端检查；不开放任意 URL、SQL、执行代码、删除、改成员权限或跨空间移动。

正文或 Office 提取内容限 64 KiB / 32000 个 JavaScript 字符单位，不截断保存。模型单次输出预算 8192 token，实际一次生成正文通常比文件大小上限短。每任务最多 16 次工具调用、40 个图步骤、120 秒；一次最多编辑一个已有文件，可在预算内创建多个新文件。Office 二进制限 5 MiB，复用已有 ZIP 展开上限；Yjs 正文不走附件覆盖接口。

## 完整文件编辑：取锁、下载、本地修改、上传

目前不要求模型找一段唯一文本再替换，也不操作网页编辑器：

1. `open_file_for_edit({nodeId})`：以当前登录用户身份申请 AGENT 独占租约，下载指定版本文件。有人把光标留在编辑区时取锁失败。
2. `write_file({content})`：在浏览器内存中修改本地文件。这一步没有上传请求。
3. `save_file({})`：把修改后的 Blob 通过已有 multipart PUT `/files/{id}/content?rowVersion=...&leaseToken=...` 上传到**原文件 ID**。收到成功响应后立即释放锁，刷新已打开文件。

| 文件 | 下载后给模型的数据 | write_file 内容 | 保存 |
| --- | --- | --- | --- |
| MD/TXT/CSV | 完整 UTF-8 文本 | 修改后的完整正文 | 原文件上传；保留原 BOM/CRLF |
| DOCX | 现有 Mammoth 导入的基础 HTML | 完整基础 HTML，段落/标题/列表/简单表格等 | 复用现有 DOCX 导出生成二进制，再 PUT 原文件 |
| XLSX | 工作表、单元格和值、只读标记 | JSON 字符串：`{"changes":[{"sheet":"数据","cell":"B2","value":12}]}` | ExcelJS 在客户端修改副本，保留未指定单元格，再导出上传 |

DOCX 为基础文档重建，图片、页眉页脚、批注与复杂排版不保留；XLSX 不重算公式，不改写已有公式、日期、合并和复杂单元格，复杂图表等高级特性不保证无损。Office 原始文件 Blob 与修改后 Blob 都留在当前面板，分别可以“下载原文件备份”和“下载助手草稿”。关闭面板会清除它们，不是永久历史版本存储。

模型拿不到租约 token；它只处理正文或单元格数据。续约、取消、版本校验和失败后的草稿保留仍走既有机制。转换完成后再次验证锁与身份，再允许上传；保存结果不确定时终止本轮整个 Agent 循环，禁止继续调用其他业务写工具，也不自动重试。锁失效和不确定保存使用明确错误提示，不误报为模型配置错误。局部精确替换工具保留作兼容，主要路径为完整本地改写。

CSV 在统一保存入口校验引号/分隔格式，错误时保留草稿且不上传，修正后可再次保存。文本与 Office 都提供原文件备份；文本草稿下载也保留 BOM 和 CRLF，与实际上传字节一致。

新增格式转换代码在 [officeFiles.ts](../frontend/web/src/agent/officeFiles.ts)，只复用现有 ExcelJS、Mammoth、DOMPurify、Tiptap 文档转换和 docx 依赖，不创建可见编辑器，不模拟点击，不增设 Agent 服务。

## 源码路线

1. [businessTools.ts](../frontend/web/src/agent/businessTools.ts)：六工具的参数、固定接口、回执与失败保护。
2. [runtime.ts](../frontend/web/src/agent/runtime.ts)：注册工具、复制任务上下文、统一写互斥、预算和取消。
3. [fileTools.ts](../frontend/web/src/agent/fileTools.ts)：既有文件编辑闭环；hasOpenFile 防止中途换空间。
4. [AgentPanel.tsx](../frontend/web/src/agent/AgentPanel.tsx)：成功后发业务变更事件。
5. [App.tsx](../frontend/web/src/App.tsx)、[FileBrowser.tsx](../frontend/web/src/FileBrowser.tsx)：刷新空间和目录，更新标签元数据，保留人工草稿。

## 功能验收

在 frontend/web 执行 `npm test -- --maxWorkers=2` 和 `npm run build`。真实旅程复用 `npm run test:agent-files`；环境准备见[文件编辑说明](agent-file-editing.md)。使用隔离数据库、Redis/S3 容器、测试账号、小文件，结束清理，不压测。真实模型配置仅从忽略文件 `.secrets/agent-test.json` 读取，不打印密钥。

新增检查覆盖六工具串联、重复调用、受邀人接受后访问、查看者拒绝、有效锁拦截、旧版本冲突，以及真实模型创建文件夹→写文件→重命名→移动后的字节和页面目录核对。此环境关闭聊天投递，只验邀请记录与接受闭环，不宣称聊天卡片已端到端送达。

原始报告和截图保存在 Git 忽略的 `frontend/web/test-results/`。继续阅读：[编辑与租约](agent-file-editing.md) → [模型调用基础](agent-phase-1.md)。

### 2026-10-28 验收结果

发布前完善：统一终止不确定写入后的 Agent 任务；文本草稿保留原 BOM/CRLF；CSV 上传前格式校验。最终前端 179 项、Core 文件锁与保存相关 27 项测试通过，类型检查和构建通过；真实功能旅程 `ccw_agentfile_330a37314c81` 的 16 组全部通过。提交与独立测试归档说明见[Agent 功能验收](testing/agent.md)。以下是先前轮次的记录。

最新完整文件改写验收：前端 24 个测试文件、176 项通过；真实旅程扩展至 **16 组全部通过**，报告为 `frontend/web/test-results/ccw_agentfile_3bd1ef13be14/report.json`。真实模型使用自然语言任务完成 MD 全文改写、DOCX 正文改写、XLSX 单元格修改，确认原节点 ID 不变、版本加一、另一账号下载内容正确、锁释放；Office 原件备份字节与输入一致，生成的本地 Blob 与服务器下载字节一致。TXT/CSV 走真实接口完成完整改写。没有压测。下列为之前一轮业务工具验收记录。

- 前端全量 23 个测试文件、170 项通过；之后补充一项停止后界面刷新用例，面板组 11 项通过。最终 TypeScript 检查与生产构建通过。
- 真实旅程 12 组全部通过，报告：`frontend/web/test-results/ccw_agentfile_bd731f155788/report.json`，截图：同目录 `agent-business-tools.png`。
- 使用真实模型完成已有文件加锁改写，以及创建文件夹、创建正文、重命名、移动四步任务；下载字节与页面目录均核对成功。
- 六个业务工具直接走真实后端完成创建新空间和邀请接受闭环；查看者权限、有效锁、旧版本拒绝检查通过。
- 首次回归在人工保存处出现一次连接失败，复验未复现；后续修正了测试把“非成员访问不可见空间”预期为 403 的错误，实际既有接口返回 404/WORKSPACE_NOT_FOUND。最终整轮通过，没有为通过测试降低业务保护。
- 隔离测试数据库、临时容器和进程已由脚本清理。该轮仅做本地功能验证，后续提交与独立测试归档见[Agent 功能验收](testing/agent.md)。
