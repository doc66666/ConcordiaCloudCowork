# ConcordiaCloudCowork

ConcordiaCloudCowork 是一个面向实时协作场景的云端协作平台，项目重点是以 Java 微服务、分布式系统和高并发处理能力构建完整后端。

## 当前进度

2026-11-17：客户端 Agent 改为显式 LangGraph 状态图，自己定义模型调用、工具执行、结束节点和调用预算；复用现有业务工具与文件租约。新增 IndexedDB 多会话、跨会话原文引用及压缩去留。实现与功能验证见[Agent 状态图](docs/agent-state-graph.md)、[记忆系统](docs/agent-memory.md)。

2026-10-28：`agent` 功能分支承接原有开发历史，接入浏览器内 LangChain.js Agent：模型直连、流式回复和取消；MD/TXT/CSV 完整正文与 DOCX/XLSX 基础内容的独占许可、客户端下载修改、上传原文件保存；创建空间、文件夹和文档、邀请成员、移动和重命名。人工内容区聚焦才持有许可，打开标签页不占用。业务操作复用现有权限、版本和文件锁，不增加 Agent 后端。使用与边界见[业务工具说明](docs/agent-business-tools.md)、[文件编辑说明](docs/agent-file-editing.md)，入门见[阶段一记录](docs/agent-phase-1.md)。

2026-10-20 架构更新：文档软亲和实验路线正式接纳到日常开发主干 `backend/development`，采用 **Core/Nacos 软亲和选路 + 跨节点共享 Redis 日志 + 提示唤醒/轮询兜底 + PostgreSQL 增量耐久与周期快照分离**。默认 `REALTIME_ROUTING_MODE=soft-affinity`、`DOCUMENT_WAKEUP_ENABLED=true`；无需 Nacos 的单节点调试可显式设置 `REALTIME_ROUTING_MODE=fixed`。不做严格文档单主、强迁已有连接或一台 Java 配一台 PG。

2026-10-22 验收收尾：最新原驱动/两分片对照六轮全部通过，正式档固定 100 连接/全体合计 100 更新每秒/60 秒；客户端与 PG 全文一致。当前固定范围验收完成，可以继续功能开发，不再默认追加压测。这不是生产容量上限或长期内存稳定结论；早期 500/50 失败等记录仍完整保留。各批次源码、结论和原始报告统一见[测试记录索引](docs/testing/README.md)。

此前验收收尾已纳入可复用测试工具、失败后的只读 PG 诊断和分阶段计时；归档整理本身未修改业务或启动服务。随后新增聊天功能及有界联调，没有重跑协作压测。当前决策及边界以[总体架构](docs/03-architecture.md)为准，迁移说明见[实时服务说明](backend/services/collaboration-service/README.md)；升级须停止全部旧版 collaboration 并正常重建 codec，禁止新旧水位语义混跑。

继续开发请选择 **`backend/development`**；GitHub 默认 `main` 仍是早期基线，本次未更改默认分支。历史测试留在各自 `backend/testing*` 分支，并增加 `archive/tests/*` 归档标签；具体角色、固定提交与使用规则见[测试记录与开发入口](docs/testing/README.md)。

现有功能还包括 Yjs 正文同步、跨节点 Presence、IndexedDB 草稿与重试、Outbox/MQ 权限失效，以及文件树删除到正文清理的闭环。2026-10-22 新增 [Rust 最小聊天](backend/services/chat-service/README.md)：私聊、空间群聊、邀请卡片与历史，暂用页面轮询，不含 WS 推送/多节点验收。2026-10-23 补齐 [普通文件最小闭环](backend/services/core-service/FILES.md)：Core 上传/下载/鉴权、私有 S3 存储、目录删除后的可靠回收，单文件最多 10 MiB；不含分片续传或文档内附件引用。下方早期功能记录不能理解为“项目仍只有认证/会话接入”，新文件能力以此说明为准。

聊天真实接口联调已完成：Core JWT、Rust、PG、Redis 的 11 个场景全部通过，包含撤权、注销、投递去重及服务停机恢复；没有浏览器联调或压测。固定源码和独立测试分支中的完整结论见[测试索引](docs/testing/README.md)，复跑见[聊天联调说明](docs/testing/chat-real-e2e.md)。

第一阶段已经完成 `core-service` 的认证基础能力：

- 用户注册、登录和 BCrypt 密码校验
- Redis 登录限流
- RS256 JWT Access Token
- Refresh Token 轮换与重放检测
- PostgreSQL Refresh Session 管理
- Redis Access Token 黑名单与即时注销
- 统一 `ApiResponse` 和异常响应

当前也已实现 Workspace 的创建、成员可见列表与详情、元数据修改和归档。创建者自动成为 `OWNER`；非成员无法读取空间，只有 `OWNER/ADMIN` 能修改，只有 `OWNER` 能归档。

2026-10-05：普通用户/空间/成员/文档查询已接入 Redis cache-aside，ticket 签发与 JOIN 内部验权共享这些实体缓存；事务提交后更新已有缓存，不预热未缓存的数据。写事务授权复核、登录凭据/锁定计数、Refresh Session 和邀请状态流转仍由数据库决定；分页结果不缓存。默认缓存 TTL 30 秒，可配置 `LOOKUP_CACHE_TTL_SECONDS`。这不是持续撤权或强一致方案，完整覆盖表、key 与故障边界见 [数据模型 §14](docs/04-data-model.md#14-查询缓存已实现2026-10-05)。

Workspace 接口均需 `Authorization: Bearer <access-token>`：

| 方法 | 路径 | 用途 |
|---|---|---|
| `POST` | `/api/v1/workspaces` | 创建；请求体 `name`、可选 `description`；返回 `201` |
| `GET` | `/api/v1/workspaces?limit=20&offset=0` | 查询当前用户参与的空间；`limit` 范围 1～100 |
| `GET` | `/api/v1/workspaces/{id}` | 查询空间详情 |
| `PUT` | `/api/v1/workspaces/{id}` | 更新名称和描述；请求体须带上次读取的 `rowVersion`，版本冲突返回 `409` |
| `DELETE` | `/api/v1/workspaces/{id}` | 归档空间，不物理删除 |

上述接口沿用 `{code,message,data}` 响应格式。Workspace 的数据库迁移为 `V002`。

文件树使用 `V004` 的 `core.document_node` 表，同时保存 `parent_id` 与 `ltree` 完整 ID 路径。已实现 `POST /api/v1/workspaces/{workspaceId}/nodes`：Bearer JWT 登录后，ACTIVE 的 OWNER/ADMIN/EDITOR 可创建文件夹或空文档目录条目；请求为 `{ "parentId": null, "name": "后端设计", "type": "FOLDER" }`，成功 HTTP 201 返回 `ApiResponse<DocumentNode>`。前端不提供路径；服务端查询同空间父文件夹、提前取号后构造 `w{workspaceId}.n{祖先ID}…n{自身ID}`，同目录重名返回 409。VIEWER 创建时返回 403，不可见空间或不存在的父节点返回 404，文档不能作为父节点。**创建入口已用 Redisson 空间树锁，先拿锁再进入事务，提交/回滚后解锁；默认等锁 1 秒、watchdog 租期 30 秒自动续期。争用超时返回 409，获取锁时 Redis 故障/中断返回 503。并发撤权/归档的一致性仍需另行协调。** 正文和上传尚未实现；重命名、移动和删除见下文。字段、流程及锁的边界集中在 [数据模型 §3.7](docs/04-data-model.md#37-document_nodev004-已实现的基础结构)。

已实现目录列表 `GET /api/v1/workspaces/{workspaceId}/nodes?parentId=10&afterId=0&limit=50`：省略 `parentId` 查询根目录，否则只查询该文件夹的直接子节点。ACTIVE 的 VIEWER 也可读；返回 `ApiResponse<List<DocumentNode>>`，空目录为 `data: []`。`limit` 默认 50、最多 100；按 ID 升序，下一页传上一页最后一个 ID 为 `afterId`，不足一页即结束。查询不拿 Redis 结构锁、不递归、不缓存；多次翻页不是同一快照，目录变化后可从 `afterId=0` 刷新。无需新增数据库迁移。

已实现重命名 `PATCH /api/v1/workspaces/{workspaceId}/nodes/{nodeId}/name`：请求 `{ "name": "新的名称", "rowVersion": 0 }`，ACTIVE 的 OWNER/ADMIN/EDITOR 可操作。成功 HTTP 200 返回更新后的 `ApiResponse<DocumentNode>`，版本加一；名称、修改时间之外，ID、父节点和路径等保持不变，目录后代不需要修改。使用与创建相同的 Redisson 空间树锁和 SQL 条件版本更新；同目录重名返回 409 `DOCUMENT_ALREADY_EXISTED`，旧版本返回 409 `DOCUMENT_VERSION_CONFLICT`，不存在/跨空间节点返回 404 `DOCUMENT_NOT_FOUND`。无需数据库迁移。

已实现同空间移动 `PATCH /api/v1/workspaces/{workspaceId}/nodes/{nodeId}/parent`：请求 `{ "targetParentId": 20, "rowVersion": 0 }`，目标 ID 为 null/省略表示空间根目录。禁止移到自身或后代；目标必须为同空间文件夹。复用空间树锁，在同一事务中修改源节点的父节点和路径、批量替换后代路径前缀；路径改变的节点版本加一。同父目录请求经过权限/版本检查后直接返回，版本不变。成功返回更新后的 `ApiResponse<DocumentNode>`；冲突不覆盖文件，也不会只提交半棵树。测试包含真实 PostgreSQL 子树更新、Spring 事务提交/失败回滚。删除见下文；正文及上传仍待实现。

已实现物理删除 `DELETE /api/v1/workspaces/{workspaceId}/nodes/{nodeId}?rowVersion=0`：无请求体，OWNER/ADMIN/EDITOR 可删除节点及全部当前后代，成功返回 HTTP 200、`ApiResponse<Boolean>` 的 `data: true`。无归档或撤销，重复删除已不存在的 ID 返回 404。使用同一空间树锁和单事务；默认最多删除 1000 个节点（含自身），由 `DOCUMENT_MAX_DELETE_NODES` 配置，超限返回 409 `DOCUMENT_DELETE_LIMIT_EXCEEDED` 且不删除任何节点。该值是开发保护值，不是性能容量承诺。源版本不代表整棵子树版本。无需数据库迁移。大规模异步操作/对象存储清理留待后续 MQ 任务设计。

空间成员管理同样需要 Access Token，所有返回值也包在 `ApiResponse` 的 `data` 字段中。只有当前 `ACTIVE` 成员能查看成员；`OWNER` 可管理非 Owner 成员，`ADMIN` 只能管理 `EDITOR/VIEWER`，也不能授予 `ADMIN`。Owner 转让不属于这组接口。

| 方法 | 路径 | 用途 |
|---|---|---|
| `GET` | `/api/v1/workspaces/{id}/members?limit=20&offset=0` | 查看 `ACTIVE/SUSPENDED` 成员，返回 `data` 数组；`limit` 范围 1～100 |
| `GET` | `/api/v1/workspaces/{id}/members/{userId}` | 查看指定成员，返回 `data` 对象 |
| `PATCH` | `/api/v1/workspaces/{id}/members/{userId}` | 修改成员角色；请求体 `{ "role": "EDITOR" }`，角色限 `ADMIN/EDITOR/VIEWER`；返回更新后的成员 |
| `DELETE` | `/api/v1/workspaces/{id}/members/{userId}` | 将成员标记为 `LEFT`，不物理删除；成功及重复移除均返回 `data: true` |

没有直接添加成员的 `POST` 接口：新成员通过接受邀请加入；`LEFT` 用户重新接受新邀请时恢复原成员行。角色或状态真正改变时，同一事务递增成员和空间各自的 `permission_version`；同角色修改、重复移除不递增。Chat 以当前有效空间成员为群成员，不另建群名单或同步副本。

成员邀请以已注册用户为对象。以下接口均需 Access Token；创建和撤销仅限 Workspace 的 `OWNER/ADMIN`，但 `ADMIN` 只能邀请 `EDITOR/VIEWER`，不能授予 `ADMIN`；接收仅限被邀请人本人：

| 方法 | 路径 | 用途 |
|---|---|---|
| `POST` | `/api/v1/workspaces/{id}/invitations` | 按邮箱查找已注册用户，指定 `ADMIN/EDITOR/VIEWER`；可选 `expiresInHours`（默认 168）；用户不存在则创建失败 |
| `DELETE` | `/api/v1/workspaces/{id}/invitations/{invitationId}` | 撤销待处理邀请，重复撤销返回成功 |
| `POST` | `/api/v1/invitations/{invitationId}/accept` | 被邀请人用自己的 Access Token 接受邀请；无请求体，成功返回 `{"code":"OK","message":"success","data":true}` |

邀请 ID 为 UUID。`V003` 保存被邀请人的 `invitee_user_id`，不保存邀请 token；请求邮箱只用于找账号。接收时核对 JWT 与指定接收人，拒绝越权、过期和不可用邀请。首次接受在同一事务修改邀请、新增/恢复成员并递增权限版本；有效成员重复接受返回 `data:true`。V007 新增 `DECLINED` 和聊天投递表，创建邀请不代表卡片已经送达。启用 `CHAT_DELIVERY_ENABLED` 并启动 Rust 后，后台可靠投递私聊卡片；详情、接受/拒绝与配置见 Chat README。不提供冗余邀请列表，邮件不在当前阶段。

## 项目结构

```text
backend/services/core-service/   当前 Java 21 Spring Boot 服务
backend/services/collaboration-service/ 独立实时集群（WS、正文同步、归档、快照、恢复）
backend/services/yjs-codec/      TypeScript 官方 Yjs 算法适配服务
backend/services/chat-service/   Rust 最小聊天服务（HTTP、独立聊天库、邀请卡片）
frontend/web/                   React + TypeScript 基础工作台
deploy/compose/local/            PostgreSQL、Redis、Nacos 本地环境
docs/                            架构、实施计划和 API 文档
```

## 本地基础设施

实时接入与正文链路已实现：Core 鉴权并选择 WS 节点，签发 30 秒一次性票据；Netty 消费票据后，JOIN 经 OpenFeign 向 Core 复核权限，再加载快照和追赶日志。各节点保存本机 Channel，共享 Redis/PG 正文数据；正文、权限撤销、Presence 与后台持久化均有对应实现。非本机部署必须配置服务凭据、可达的 wss 入口并隔离内部接口。流程、默认配置及新版本尚未验收的边界见 [实时服务说明](backend/services/collaboration-service/README.md)。

最小前端已接入登录/会话恢复、空间与文件树 CRUD、Y.Text 正文协作、在线状态、本地草稿及最小聊天与邀请面板；上传与编辑器交互完善仍是后续工作。

Java 服务启动到 8080 后，在 `frontend/web` 运行 `npm ci`、`npm run dev`，访问 <http://127.0.0.1:5173/>。开发账号、测试命令及功能边界见 [前端使用说明](frontend/web/README.md)。

在 WSL 中进入 `deploy/compose/local`，复制环境变量示例并启动容器：

```bash
cp .env.example .env
docker compose up -d
```

Java 应用使用 `local` Profile，从 Windows/IDEA 启动 `core-service`。

新建的 `collaboration-service` 可独立启动，不需要数据库或 `local` Profile；HTTP 默认 `127.0.0.1:8081`。父 POM 统一依赖版本，不合并两个服务的运行进程。启动及验证方式见 [实时服务骨架说明](backend/services/collaboration-service/README.md)。

详细步骤参见 [Day 1 启动文档](docs/10-day-1-bootstrap.md)，当前已实现认证接口参见 [OpenAPI 文档](docs/api/openapi-implemented-auth-v0.1.yaml)。
