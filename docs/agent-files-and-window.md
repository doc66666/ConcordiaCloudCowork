# Agent 文件操作、窗口与历史引用修复（2026-12-08）

## 使用方式

先选择空间，打开空间助手。在“设置”填写 OpenAI 兼容 API 地址、模型名称和 Key。
配置保存在此浏览器的 localStorage，以当前登录用户 ID 隔离；新会话、切换空间、关闭再打开均沿用。
不会上传到 Concordia。Key 会发送到用户配置的模型服务；共享电脑使用后可点“清除本机模型配置”。
这不是加密保险箱，清除站点数据会清除配置及 IndexedDB 会话。

标题栏可拖动，右下角可缩放，双击标题栏或点击恢复按钮可复位。对话、会话与记忆、设置是独立视图，切换不会中断流式输出。

## 文件工具

| 工具 | 行为 |
| --- | --- |
| create_document | 任意合法 UTF-8 文本/代码文件名，例如 `.cpp`、`.rs`、`.json`、无后缀文件。客户端 Blob + 现有上传接口 |
| create_file | utf8 文本、base64 真实字节、docx 段落、xlsx 工作表 JSON。Office 使用现有依赖生成真实文件包 |
| open_file_for_edit | 查节点类型，先锁后重读；FILE 下载最新版本，DOCUMENT 读取完整 Yjs 状态 |
| write_file / replace_file_text | 仅修改客户端草稿；二进制完整替换需显式 format=base64 |
| save_file | 使用锁与版本保存。只有已确认持久化才返回 saved=true |
| rename_node / move_node / delete_node | 复用原接口，携带目录返回的 rowVersion；删除必须来自用户明确要求 |

`DOCUMENT_NOT_FOUND` 不能解释成“不支持某个后缀”。原问题是 DOCUMENT 被误发到仅处理 FILE 的附件锁接口。
重命名也不改变节点类型。本次工具按 type 分流，不根据后缀猜测存储类型。

## 实时文档编辑数据流

```mermaid
sequenceDiagram
    participant A as 浏览器 Agent
    participant C as Core
    participant R as Collaboration / Redis
    participant P as PostgreSQL
    participant B as 其他浏览器
    A->>C: 获取 DOCUMENT 编辑许可（用户 JWT）
    C->>C: 当前用户/空间/文档/角色检查
    C->>R: 内部凭据 + 服务端确定的 userId
    R->>R: Lua 检查人工焦点租约与 Agent 独占租约
    R-->>A: 30秒租约（不交给模型）
    A->>C: 带许可重读 Yjs 快照和已接收增量
    R-->>A: 合并状态、generation、serverSeq
    A->>A: Y.Doc 本地修改，编码增量
    A->>C: 上传增量 + 预期水位 + 许可
    R->>R: 同一 Lua 原子检查许可、代次、水位并追加 Stream
    R-->>B: 原同步链路广播更新
    R->>P: 归档增量，确认持久化水位
    R-->>A: accepted / durable
    A->>C: 释放许可
```

人工编辑仅在编辑区真正获得焦点时申请 HUMAN 许可；打开标签页本身不申请。HUMAN 可以共存，AGENT 独占。
人工失焦释放，浏览器每 10 秒内续约，服务端 30 秒到期回收。
Redis key 统一由 DocumentUpdateLogKeys 生成，所有同文档 key 共享 hash tag，支持多 Collaboration 实例共用锁状态。
普通 WebSocket 更新也在追加 Lua 内检查 Agent 独占锁，不能绕过前端 UI。
Agent 的预期 head 与追加在同一个 Lua 内比较；过期许可、变化的代次/水位均拒绝保存。
用户身份由 Core JWT 获取，不能由模型或客户端自行填写。内部请求沿用独立服务凭据和 Nacos/Feign。
Agent 显式保存最多等待约 2 秒归档；未确认 durable 时保留草稿、报告结果不确定，不盲目重传。

## 历史引用的真实含义

`read_session_history` 读取用户在“会话与记忆”勾选的来源；不是服务器数据库，也没有 @ 入口。
它按消息分页返回原文。只需读完被选中的单条消息，即可 `select_session_context`；无需读完整个会话。
来源、消息 ID、原文和选择理由一并保留。历史快照不是实时文件状态，历史助手推断也可能错误。

旧版会在后续上下文用一句“历史读取结果不重复展开”省略旧的读取正文，模型误把它解释成“工具经常失败”。
现在用 `historical_read_receipt / previously_returned` 明确标注成功的旧读取索引。
本轮工具仍返回真实原文。选择一条消息也不会隐藏同页尚未选择的其他消息。

## 当前边界

- 普通文本或实时文档的整篇编辑限 64 KiB / 32000 字符；不截断覆盖。
- Office 原件限 5 MiB，DOCX 基础正文重建，复杂排版不保留；XLSX 公式不重算。
- 小型非文本附件可读取 base64 并替换字节；上传最多 10 MiB，替换最多 5 MiB，另受模型/上下文预算约束。
- “任意文件上传”表示不限制合法后缀，不能把普通文本改名成 PDF/图片充当有效二进制，也不会执行模型生成的程序。
- 一个 Agent 任务编辑一个已有文件；可生成多个新文件并调用管理工具。

## 验证

`npm test`、`npm run build`；Java 定向测试覆盖权限、文件锁、快照和文件服务。
`scripts/test-document-edit-redis.py` 使用随机隔离 key 验证真实 Redis 互斥、租约过期、身份隔离、重复提交、水位冲突及删除代次，结束后只删除自己的 key。
`frontend/web/scripts/agent-files-browser.mjs` 在指定部署创建两个临时用户与测试空间，操作真实浏览器和业务接口。
模型 SSE 使用确定性测试返回，不消耗付费模型；这检验工具调用执行链，不代表外部模型一定正确选工具。
截图、原始结果和部署记录保存在独立测试分支；不做压测，不使用用户原有文档作为测试样本。
