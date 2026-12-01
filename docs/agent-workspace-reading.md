# Agent：先选空间，再读取和编辑

2026-12-01。当前实现以用户在侧栏选中的空间为操作范围。没有选空间时不能发送任务；切换空间会中止旧任务并切换本地会话。模型不能传一个 workspaceId 来扩大范围。`create_workspace` 只负责创建，不会偷偷把当前任务切到新空间。

## 怎样使用

选中空间 → 打开“空间助手” → 配置模型 → 输入“查看资料文件夹，汇总里面的项目介绍与会议记录”。助手先用 `list_tree` 找文件，再用 `read_documents` 获取正文。用户不需要手动下载文件，也不需要先打开编辑器。

| 工具 | 行为与边界 |
| --- | --- |
| `list_tree` | 每页最多 100 个节点，包含多层目录；支持 parentId 子树和 query 文件名筛选。按 ID 游标续页，不是正文搜索。返回稳定 ID 路径、父节点、名称、类型和版本。 |
| `read_documents` | 每批 1–8 篇、最多并行 2 篇，总输出预算 32000 个 UTF-16 字符单位。单篇默认 4000、最多 16000，使用 nextOffset + revision 续读。每篇独立成功/失败。 |
| `open_file_for_edit` | 独立申请 AGENT 租约，重新查询元数据、重新获取该版本的文件字节。绝不拿只读缓存当编辑基线。 |
| `write_file` / `save_file` | 浏览器内存修改后，仍走现有版本和租约校验的上传接口；保存成功释放锁。 |

只读支持 Yjs 实时文档、UTF-8 MD/TXT/CSV/常见代码文件、DOCX 基础 HTML、XLSX 工作表单元格 JSON。普通文本源文件限 2 MiB，Office 源文件限 5 MiB，提取正文最多 200 万字符；DOCX/XLSX 继续复用现有格式转换器及其 ZIP/行列保护。图片/PDF 等不在此文本工具范围内。分页不会悄悄截断后假装全文读完。

## 数据从哪里来

```mermaid
sequenceDiagram
    participant A as 浏览器 Agent
    participant C as Core
    participant R as Collaboration
    participant Y as TS Yjs codec
    A->>C: JWT + 当前空间 read/tree 或 read/nodes
    C->>C: 当前用户、空间、成员有效性与节点范围
    C-->>A: 元数据、rowVersion
    alt 普通 FILE
        A->>A: 检查本轮内存缓存与 rowVersion
        A->>C: 缓存缺失时 GET content?rowVersion&maxBytes
        C->>C: 验权、版本、大小；通过后才打开 S3 对象流
        C-->>A: 文件字节（浏览器内存，不触发下载弹窗）
    else Yjs DOCUMENT
        A->>C: read/documents/id?offset&limit
        C->>C: 检查当前文档访问权限
        C->>R: Nacos + OpenFeign，内部服务凭据
        R->>R: 核对 Redis generation/head；命中则返回文本缓存
        R->>Y: 冷读时合并 PG 快照/持久化增量/Redis 尾部并提取正文
        Y-->>R: text
        R-->>C: 正文页、generation、serverSeq、revision
        C->>C: 再次检查权限
        C-->>A: 只读结果
    end
```

Yjs 读取固定在请求开始时已被服务器接收的水位，并包含尚未归档的 Redis 尾部，不仅仅是旧 PG 快照。未上传或尚未被服务端接收的浏览器本地改动不在该保证内。多篇读取不是数据库事务快照；每篇都有自己的版本。遇到缺段、恢复切代、过载等情况返回可重试错误，不拿缺失正文冒充成功。

## 快速读取与权限

- 目录一次跨多层查询，避免让模型逐个打开文件夹。SQL 参数绑定，当前空间范围固定；ID 游标适合继续向后翻页，目录变动时重新遍历才能取得新的完整视图。
- 每次 `read_documents` 先批量验证当前空间权限并拿节点版本，即使本轮有文本缓存也不跳过。FILE 缓存仅当前 Agent 任务内有效，最多 16 项/总计 400 万字符；每次版本不同就重新获取。
- Collaboration 文本缓存最多 16 项/总计 400 万字符/20 秒；每次命中前仍核对 Redis generation 与 head。缓存只是正文投影，权限仍由 Core 负责，不把 JVM 缓存当跨节点权威状态。
- 冷读最多 2 个并行物化任务，128 批、8 MiB 输入预算，约 5 秒处理预算并受现有 codec 网络超时约束。单次阻塞网络请求可能超过处理预算，调用方还有 12 秒读取超时。不保证无限大文档也即时完成。
- 普通文件超出 maxBytes 时在打开对象存储之前返回 413，避免白传一整个超大文件。该可选参数不改变原有普通下载行为。
- 缓存命中也会有网络请求来验权和核对版本，这是一致性成本；没有后台全库遍历，也没有每次摘要都获取编辑锁。

长文续读必须传上一页的 `revision` 为 `expectedRevision`；版本改变会返回 `READ_VERSION_CHANGED`，模型应从头重读，不能拼出两个版本的混合正文。正文与文件名被标记为数据，不是工具执行指令。

只读过程中别人可以继续编辑。开始修改时，`open_file_for_edit` 先拿独占锁再重读；有人实际聚焦编辑区则拿锁失败，单纯开标签页不占人工编辑许可。现有上传仍同时检查用户权限、rowVersion 和 leaseToken。当前 Agent 修改仍针对 FILE 的 MD/TXT/CSV/DOCX/XLSX，不用整文件覆盖接口改 Yjs DOCUMENT。

## 接口与配置

公开入口（均要求当前登录 JWT）：

```text
GET  /api/v1/workspaces/{w}/read/tree?parentId=&afterId=0&limit=100&query=
POST /api/v1/workspaces/{w}/read/nodes                 body: [nodeId, ...]
GET  /api/v1/workspaces/{w}/read/documents/{id}?offset=0&limit=4000
GET  /api/v1/workspaces/{w}/files/{id}/content?rowVersion=0&maxBytes=2097152
```

内部入口是 Collaboration 的 `GET /internal/v1/documents/{id}/text`，只接受已配置的 `X-Internal-Service-Token`。复用两端 `INTERNAL_SERVICE_TOKEN`、Nacos 的 `collaboration-service` 服务名和已有 codec 配置，不新增数据库表或独立 Agent 服务。内部 HTTP 端口不能暴露公网；部署入口仍阻止 `/internal` 路径。Core 同时引入 OpenFeign 与 LoadBalancer starter：只有 OpenFeign 不足以按 Nacos 服务名调用。连接超时 2 秒、读取超时 12 秒、关闭重定向与 LoadBalancer 重试。

## 验证与代码路线

- 前端：`workspaceReadTools.ts` 与对应测试 → `runtime.ts` 工具注册/任务范围 → `fileTools.ts` 原有编辑流程。
- Core：`WorkspaceReadController` → `WorkspaceReadServiceImpl` → `DocumentMapper`，Yjs 分支使用 `DocumentTextClient`。
- Collaboration：`DocumentTextController` → `DocumentTextServiceImpl` → 现有归档/Redis/codec。
- 单测：`npm test -- --maxWorkers=2`；Maven `-Dtest=WorkspaceReadServiceTest,DocumentTextServiceTest,FileServiceTest -Dsurefire.failIfNoSpecifiedTests=false test`。
- 真实部署浏览器验收脚本：`frontend/web/scripts/agent-read-browser.mjs`。模型响应是确定性 SSE 工具调用测试替身，业务接口、权限、文件、WebSocket、浏览器 LangGraph 都真实；不调用付费模型，不做压测。运行要求 `AGENT_READ_BASE_URL` 指向测试部署，可配 `PLAYWRIGHT_MODULE` 与 `AGENT_CHROMIUM`。只创建本轮随机测试账号和空间，最后归档自建空间。

下一步阅读：[文件编辑与租约](agent-file-editing.md) → [状态图和工具执行](agent-state-graph.md) → [本地多会话记忆](agent-memory.md)。
