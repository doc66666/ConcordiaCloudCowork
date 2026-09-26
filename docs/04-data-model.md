# ConcordiaCloudCowork 数据模型与持久化边界

> 文档状态：初始设计基线 v0.1  
> 适用阶段：Phase 1～Phase 9  
> 数据库基线：PostgreSQL 18.6、Flyway、MyBatis  
> 相关文档：`ConcordiaCloudCowork-调研与实施计划.md`、`docs/06-realtime-protocol.md`

本文不是一次性要求创建全部表的“大而全 DDL”。它定义数据所有权、事实源、不变量和分阶段迁移顺序。每进入一个阶段，只执行该阶段迁移，并用 Testcontainers 验证约束、索引和恢复路径。

---

## 1. 先固定的设计决策

### 1.1 数据事实源

| 数据 | 权威事实源 | 非权威副本/缓存 | 说明 |
|---|---|---|---|
| 用户、凭据、刷新会话 | PostgreSQL identity 表 | JWT claims、权限缓存 | JWT 只是带时效的声明 |
| Workspace、成员、邀请 | PostgreSQL workspace 表 | Redis 权限缓存 | 成员变更必须递增 `permission_version` |
| 文档标题、归档状态等元数据 | PostgreSQL `document` | 列表缓存、搜索索引 | v0.1 标题不放进 Y.Doc，避免双写 |
| 文档正文 | 最近的 `VALID` snapshot + 其后的 operation log | owner 内存中的 Y.Doc、浏览器 IndexedDB、`document_projection`、Elasticsearch | snapshot 是恢复加速器，operation 是增量耐久事实 |
| 未收到 ACK 的本地编辑 | 浏览器 IndexedDB pending outbox | 浏览器内存 | 服务端尚未承诺耐久，不属于服务端事实 |
| 评论正文 | PostgreSQL `comment` | 搜索投影 | 评论锚点是 Y.RelativePosition bytes |
| Presence/光标/选区 | owner/gateway 内存 | Redis 粗粒度在线摘要 | 可丢弃，不写 operation log |
| 可靠领域事件 | 业务表 + 同事务 `outbox_event` | RocketMQ | MQ 是传输层，不是业务事实源 |
| 搜索内容 | 文档事实源 | Elasticsearch | ES 必须可全量重建 |
| 文件元数据 | PostgreSQL file 表 | 缓存 | 文件字节在 S3 兼容对象存储 |
| 已确认预约 | PostgreSQL reservation 表 | Redis hold/库存镜像 | Redis hold 是短期协调状态，必须可对账 |

### 1.2 Y.Doc 正文只有一个事实源

v1 明确**不创建权威的 `document_block` 表**，也不把每个段落的文本同步写入 PostgreSQL 行：

```text
document（标题、状态、Workspace、审计字段）
  └─ document_snapshot + document_operation_batch（Y.Doc 正文的耐久表示）
       └─ owner 内存中的 Y.Doc（运行时物化）
            └─ Tiptap/ProseMirror 顶层 block，blockId 存在 Y.Doc 内
```

原因：若同时维护 `document_block.content`、Y.Doc 和 Elasticsearch，将产生三个可被误当成事实源的正文副本，并引入无法原子提交的双写。

约束如下：

- `document_projection.document_json/plain_text` 是 `collab-codec-service` 异步生成的**可丢弃投影**，不可被业务接口直接修改。
- Elasticsearch 只消费投影事件，不接受正文写入。
- `block_id` 仅作为评论、任务、附件定位提示；block 的真实内容仍在 Y.Doc 中。
- v0.1 的 `document.title` 是独立元数据事实。若以后需要多人协同编辑标题，必须先写迁移 ADR，将标题一次性迁入 Y.Doc，不能长期双写。
- 恢复正文时只允许执行：`latest VALID snapshot + (snapshot.last_server_seq, durable_high_watermark] operations`。

### 1.3 ID、时间和编码约定

- 业务主键使用正数 `BIGINT`，由应用的单调 ID 生成器产生；禁止依赖跨服务共享的自增序列。
- 所有 BIGINT ID 在 JSON 中编码成十进制字符串，避免 JavaScript `Number` 精度丢失。
- UUID（事件、请求、客户端实例）使用 PostgreSQL 原生 `UUID`；网络中使用标准小写带连字符文本或协议规定的 16 bytes。
- 时间使用 `TIMESTAMPTZ(3)`；数据库与会话时区固定为 UTC，Java 边界使用 `Instant`/`OffsetDateTime` 和 ISO-8601。
- 金额若后续出现，使用最小货币单位的 `BIGINT`，不使用浮点数。
- 数据库使用 UTF-8 编码；邮箱仍保存显式 `email_normalized`，不要依赖数据库默认 collation 实现登录语义。token hash、checksum 使用 `BYTEA`。
- 枚举先用 `VARCHAR` + `CHECK`，便于阅读和迁移；不能把 Java ordinal 持久化。
- 所有 hash/checksum 明确算法；v0.1 内容 checksum 使用 SHA-256 `BYTEA`，并用 `CHECK (octet_length(checksum) = 32)` 限制长度。

### 1.4 通用审计列

业务聚合表按需包含：

| 字段 | 类型 | 规则 |
|---|---|---|
| `created_at` | `TIMESTAMPTZ(3)` | 非空，UTC |
| `created_by` | `BIGINT` | 系统任务可为空 |
| `updated_at` | `TIMESTAMPTZ(3)` | 非空，UTC |
| `updated_by` | `BIGINT` | 系统任务可为空 |
| `row_version` | `BIGINT` | 非空默认 0，用于乐观锁 |

不对所有表机械加入 `deleted`。只有明确支持恢复的聚合才使用 `archived_at` 或 `deleted_at`；高吞吐日志表使用保留策略和物理清理。

### 1.5 PostgreSQL 专用基线

- 数据库 `concordia_cloud_cowork` 使用 UTF-8，服务连接时显式设置 `TimeZone=UTC`，认证使用 SCRAM-SHA-256。
- Phase 1 只使用 `core` schema 和专用 role；提取微服务时再建立服务专属 schema/role，并撤销旧 owner 的写权限。
- 默认事务隔离级别使用 `READ COMMITTED`；并发正确性优先依靠唯一约束、条件 `UPDATE`、行锁和 fencing。只有经过实验的特定用例才提升到 `SERIALIZABLE`。
- Outbox relay、过期任务和批量清理使用 `FOR UPDATE SKIP LOCKED` 分批抢占，必须记录扫描水位并保证任务幂等。
- advisory lock 可以用于低风险运维互斥，但不能代替 collaboration owner 的 lease、epoch 与持久化 fencing。
- `JSONB` 只保存确实半结构化且可重建的 payload/projection；租户键、状态、版本和查询条件仍使用普通列与索引。
- PostgreSQL DDL 通常可事务化；需要 `CREATE INDEX CONCURRENTLY` 时放入明确标记为非事务的独立 Flyway migration，不能与普通 DDL 混在同一迁移中。

---

## 2. 分阶段建模总览

| 阶段 | 新增表 | 在这一阶段解决的问题 |
|---|---|---|
| Phase 1：控制面 | `app_user`、`user_credential`、`refresh_session`、`workspace`、`workspace_member`、`workspace_invitation`、`document`、`document_permission` | 登录、租户、RBAC、文档元数据 |
| Phase 2：浏览器 Yjs PoC | 无新增服务端表 | 理解 update、state vector、awareness 与离线收敛 |
| Phase 3：单节点实时协作 | 无正文持久表；WS ticket/presence 暂存单实例内存 | 验证 Java Netty + 浏览器 Yjs 协议、权限和背压 |
| Phase 4：可靠协作 | `document_stream_head`、`document_operation_batch`、`document_snapshot`、`document_projection`、`document_named_version`、`comment`、`comment_anchor` | durable ACK、去重、恢复、快照、评论锚点 |
| Phase 5：双节点 | 扩充 `document_stream_head` 的 lease/epoch 字段；不新造 owner 表 | Single Writer、fencing、failover |
| Phase 6：可靠事件 | `outbox_event`、`consumed_event`、`task`、`task_assignee`、`notification` | RocketMQ、搜索投影、任务与通知 |
| Phase 7：文件 | `file_blob`、`file_object`、`multipart_upload`、`multipart_part`、`file_reference` | S3 分片上传、同租户去重、引用保护 |
| Phase 8：服务拆分 | 不按表随意再拆；按所有权迁移至独立 schema | 每服务独占 schema/user，禁止跨 schema join |
| Phase 9：预约 | `reservation_resource`、`reservation_campaign`、`reservation_inventory`、`reservation_request`、`reservation_order`、`reservation_compensation` | 幂等请求、库存、补偿、对账 |

Phase 2～3 不提前创建 Phase 4、6、7、9 的表。迁移的出现应与可运行的纵向功能同时发生。

---

## 3. Phase 1：身份、Workspace 与文档元数据

### 3.1 `app_user`

全局登录主体，不属于某一个 Workspace。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 用户 ID |
| `email` | `VARCHAR(320)` | NOT NULL | 展示用原始邮箱 |
| `email_normalized` | `VARCHAR(320)` | NOT NULL | 小写、规范化后的登录键 |
| `display_name` | `VARCHAR(80)` | NOT NULL | 显示名 |
| `avatar_url` | `VARCHAR(512)` | NULL | 头像地址 |
| `status` | `VARCHAR(16)` | NOT NULL | `ACTIVE/LOCKED/DISABLED` |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 审计时间 |
| `row_version` | `BIGINT` | NOT NULL DEFAULT 0 | 乐观锁 |

约束与索引：

- `PRIMARY KEY (id)`。
- `UNIQUE (email_normalized)`；若需要命名约束，使用 `CONSTRAINT uk_user_email_normalized UNIQUE (email_normalized)`。
- `CHECK (status IN ('ACTIVE','LOCKED','DISABLED'))`。

### 3.2 `user_credential`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `user_id` | `BIGINT` | PK, FK | 对应用户 |
| `password_hash` | `VARCHAR(255)` | NOT NULL | Argon2id/bcrypt 编码串，含参数和 salt |
| `password_changed_at` | `TIMESTAMPTZ(3)` | NOT NULL | 令牌整体失效判断依据之一 |
| `failed_attempts` | `INT` | NOT NULL DEFAULT 0 | 连续失败次数 |
| `locked_until` | `TIMESTAMPTZ(3)` | NULL | 临时锁定截止时间 |
| `updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 修改时间 |

密码、token 和 secret 永不写明文，日志也不得输出 hash。

### 3.3 `refresh_session`

每次 refresh rotation 生成新行，保留 token family 链以识别重放。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `UUID` | PK | refresh session ID |
| `family_id` | `UUID` | NOT NULL | 同一登录链 |
| `user_id` | `BIGINT` | NOT NULL | 用户 |
| `token_hash` | `BYTEA` | NOT NULL | 高熵 token 的 SHA-256，长度固定 32 bytes |
| `device_id` | `UUID` | NOT NULL | 浏览器设备标识 |
| `parent_id` | `UUID` | NULL | 上一个 session |
| `replaced_by_id` | `UUID` | NULL | 轮换后新 session |
| `issued_at` | `TIMESTAMPTZ(3)` | NOT NULL | 签发时间 |
| `expires_at` | `TIMESTAMPTZ(3)` | NOT NULL | 到期时间 |
| `consumed_at` | `TIMESTAMPTZ(3)` | NULL | 已用于轮换 |
| `revoked_at` | `TIMESTAMPTZ(3)` | NULL | 主动/家族撤销 |
| `revoke_reason` | `VARCHAR(32)` | NULL | `LOGOUT/REUSE/ADMIN/...` |

约束与索引：

- `UNIQUE (token_hash)`；`INDEX (user_id, expires_at)`；`INDEX (family_id, issued_at)`。
- 对已 `consumed_at` 的 token 再次刷新视为 reuse，事务内撤销整个 family。

### 3.4 `workspace`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 租户根 ID |
| `name` | `VARCHAR(120)` | NOT NULL | 名称 |
| `slug` | `VARCHAR(80)` | NOT NULL | URL 标识，全局唯一 |
| `owner_user_id` | `BIGINT` | NOT NULL | 当前 Owner |
| `status` | `VARCHAR(16)` | NOT NULL | `ACTIVE/SUSPENDED/ARCHIVED` |
| `permission_version` | `BIGINT` | NOT NULL DEFAULT 1 | 空间级权限版本；成员关系变化后递增，预留给将来的权限缓存/实时连接失效校验，当前运行时尚未消费 |
| 通用审计列 | 见 1.4 | | |

约束与索引：`UNIQUE (slug)`、`INDEX (owner_user_id, status)`。

`workspace.permission_version` 不等于 `row_version`：前者表示权限状态变化，接收成员邀请会加 1；后者用于 Workspace 元数据修改时的乐观锁校验，不能拿来替代权限版本。

### 3.5 `workspace_member`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 成员关系 ID |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `user_id` | `BIGINT` | NOT NULL | 用户 |
| `role` | `VARCHAR(16)` | NOT NULL | `OWNER/ADMIN/EDITOR/VIEWER` |
| `status` | `VARCHAR(16)` | NOT NULL | `ACTIVE/SUSPENDED/LEFT`；详见下方状态说明 |
| `permission_version` | `BIGINT` | NOT NULL DEFAULT 1 | 成员级权限版本，首个成员关系从 1 开始；预留给将来的单成员权限缓存失效，目前运行时尚未消费 |
| `joined_at` | `TIMESTAMPTZ(3)` | NULL | 加入时间 |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 审计时间 |

约束与索引：

- `UNIQUE (workspace_id, user_id)`，防止重复成员。
- `INDEX (user_id, status, workspace_id)`，支持“我的 Workspace”。
- `INDEX (workspace_id, role, status, id)`，支持按空间和状态查询成员。
- Owner 变更是领域事务：更新 `workspace.owner_user_id` 与相关 member role，不能靠唯一索引独自完成。

成员状态含义：`ACTIVE` 是有效成员，可以按角色访问空间；`SUSPENDED` 是保留关系但暂时禁止访问；`LEFT` 是已退出的历史关系，也不可访问。创建空间和接受邀请使成员成为 `ACTIVE`；移除成员只将原行标记为 `LEFT`，不物理删除。`SUSPENDED` 暂无单独的管理接口。由于 `(workspace_id, user_id)` 唯一，`LEFT` 用户重新接受新邀请时更新原成员行恢复为 `ACTIVE`，不能再插入第二行。

成员管理接口：`GET /api/v1/workspaces/{workspaceId}/members?limit=20&offset=0` 列出 `ACTIVE/SUSPENDED` 成员，`GET /api/v1/workspaces/{workspaceId}/members/{userId}` 查看单个成员，二者仅供当前 `ACTIVE` 成员使用。`PATCH` 同一成员路径仅接收 `ADMIN/EDITOR/VIEWER` 目标角色，`DELETE` 同一路径将成员置为 `LEFT`；两者返回 `ApiResponse<WorkspaceMember>`、`ApiResponse<Boolean>`，重复移除返回 `data: true`。不提供直接添加成员的 `POST`：新成员只能接受邀请加入。`OWNER` 可管理非 Owner 成员；`ADMIN` 只能管理 `EDITOR/VIEWER`，且不能授予 `ADMIN`；Owner 转让另行设计。角色或状态实际变化时，在同一事务中递增 `workspace_member.permission_version` 与 `workspace.permission_version`；无变化时不递增。群聊成员同步留给聊天微服务。

### 3.6 `workspace_invitation`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `UUID` | PK | 邀请 ID |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `invitee_user_id` | `BIGINT` | NOT NULL | 被邀请的已注册用户，关联 `app_user.id` |
| `role` | `VARCHAR(16)` | NOT NULL | 目标角色，不允许 `OWNER` |
| `status` | `VARCHAR(16)` | NOT NULL | `PENDING/ACCEPTED/REVOKED/EXPIRED` |
| `invited_by` | `BIGINT` | NOT NULL | 邀请人 |
| `expires_at/accepted_at` | `TIMESTAMPTZ(3)` | NOT NULL/NULL | 生命周期 |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 审计时间 |

约束与索引：`INDEX (workspace_id, status, expires_at)`；同一 Workspace/用户只允许一条待处理邀请，使用 PostgreSQL partial unique index：`UNIQUE (workspace_id, invitee_user_id) WHERE status = 'PENDING'`。创建时用请求邮箱查询已注册用户；找不到账号则失败，不插入邀请。`OWNER` 可邀请 `ADMIN/EDITOR/VIEWER`，`ADMIN` 只能邀请 `EDITOR/VIEWER`。邮箱不是邀请表字段，也不生成秘密邀请 token。

邀请 ID 是未来聊天私信卡片引用的业务 ID，不是接受邀请的凭证。接收接口为 `POST /api/v1/invitations/{invitationId}/accept`，要求被邀请人的 Bearer JWT，无请求体，返回 `ApiResponse<Boolean>`（成功时 `data: true`）。服务端从 JWT 取得用户 ID，与 `invitee_user_id` 核对；不存在或不是目标接收人返回 `404`，邀请已撤销/过期、空间不再 `ACTIVE` 或用户不再可用返回 `409`。首次成功须在一个数据库事务内检查邀请 `PENDING` 和时效、新增 `ACTIVE` 的 `workspace_member` 或将该用户的 `LEFT` 旧行恢复为 `ACTIVE`、标记邀请 `ACCEPTED`，并将 `workspace.permission_version` 递增 1；恢复旧行时也递增该成员的 `permission_version`。`UNIQUE (workspace_id, user_id)` 防止重复成员。同一接收人重复接受且其成员关系仍 `ACTIVE` 时返回 `200`、`data: true`，不再改变成员或再次递增版本。私信卡片的投递应发生在邀请创建事务提交后，聊天微服务 API 与进入 Workspace 群聊均为 TODO；当前创建邀请不代表消息已送达，也不提供冗余的邀请列表接口。

### 3.7 `document`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 文档 ID |
| `workspace_id` | `BIGINT` | NOT NULL | 租户隔离键 |
| `title` | `VARCHAR(255)` | NOT NULL | v0.1 元数据事实源 |
| `status` | `VARCHAR(16)` | NOT NULL | `ACTIVE/ARCHIVED/QUARANTINED` |
| `created_by` | `BIGINT` | NOT NULL | 创建人 |
| `updated_by` | `BIGINT` | NOT NULL | 最近元数据修改人 |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 时间 |
| `archived_at` | `TIMESTAMPTZ(3)` | NULL | 归档时间 |
| `row_version` | `BIGINT` | NOT NULL DEFAULT 0 | 元数据乐观锁 |

约束与索引：

- `UNIQUE (workspace_id, id)`，作为所有子表复合外键目标。
- `INDEX (workspace_id, status, updated_at DESC, id DESC)`，支持文档列表 keyset 分页。
- 标题可重复，不建立 `(workspace_id,title)` 唯一约束。

### 3.8 `document_permission`

只保存相对 Workspace RBAC 的显式覆盖。没有覆盖时按成员角色计算。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 权限记录 |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `document_id` | `BIGINT` | NOT NULL | 文档 |
| `subject_type` | `VARCHAR(16)` | NOT NULL | v0.1 为 `USER`，以后可加 `GROUP` |
| `subject_id` | `BIGINT` | NOT NULL | 主体 ID |
| `permission` | `VARCHAR(16)` | NOT NULL | `NONE/READ/COMMENT/EDIT/MANAGE` |
| `permission_version` | `BIGINT` | NOT NULL DEFAULT 1 | 撤权事件版本 |
| `created_by` | `BIGINT` | NOT NULL | 操作者 |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 审计时间 |

约束与索引：`UNIQUE (workspace_id, document_id, subject_type, subject_id)`、`INDEX (workspace_id, subject_type, subject_id, document_id)`。

---

## 4. Phase 4～5：可靠协作、快照与 owner fencing

### 4.1 `document_stream_head`

每个文档恰好一行，是 `server_seq` 分配、当前 snapshot 指针和 owner lease 的协调点。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `document_id` | `BIGINT` | PK | 文档 |
| `owner_node_id` | `VARCHAR(64)` | NULL | 当前 owner；Phase 4 单节点也填写 |
| `owner_epoch` | `BIGINT` | NOT NULL DEFAULT 0 | 单调递增 fencing token |
| `lease_until` | `TIMESTAMPTZ(3)` | NULL | 以数据库时间判断 |
| `last_server_seq` | `BIGINT` | NOT NULL DEFAULT 0 | 已提交最大序号，即 durable watermark |
| `min_retained_server_seq` | `BIGINT` | NOT NULL DEFAULT 1 | 可直接 delta catch-up 的最小序号 |
| `current_snapshot_id` | `BIGINT` | NULL | 当前已验证快照 |
| `stream_status` | `VARCHAR(16)` | NOT NULL | `READY/RECOVERING/QUARANTINED` |
| `updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 更新时间 |
| `row_version` | `BIGINT` | NOT NULL DEFAULT 0 | CAS |

关键约束：

- `UNIQUE (workspace_id, document_id)`。
- `CHECK (last_server_seq >= 0)`、`CHECK (owner_epoch >= 0)`。
- 获取 lease、增加 epoch、续期都必须通过带旧版本/过期条件的 SQL；Nacos 和 Redis 不是真相源。
- append 事务必须检查 `owner_node_id`、`owner_epoch`、`lease_until > clock_timestamp()`，旧 owner 条件更新为 0 行时立即停止写入。lease 逻辑统一使用数据库时钟。

### 4.2 `document_operation_batch`

虽然表名保留 `batch`，v0.1 **一行对应一个客户端 Yjs update envelope**。owner 可以在同一数据库事务批量插入多行，但不能先把不同客户端更新合成一个失去独立幂等键的 blob。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 物理行 ID |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `document_id` | `BIGINT` | NOT NULL | 文档 |
| `server_seq` | `BIGINT` | NOT NULL | owner 分配的耐久顺序 |
| `owner_epoch` | `BIGINT` | NOT NULL | 接受写入时 epoch |
| `user_id` | `BIGINT` | NOT NULL | 从已认证连接得到，不信任客户端声明 |
| `device_id` | `UUID` | NOT NULL | 审计维度 |
| `client_instance_id` | `UUID` | NOT NULL | 客户端幂等身份 |
| `client_seq` | `BIGINT` | NOT NULL | 客户端实例内单调递增 |
| `update_bytes` | `BYTEA` | NOT NULL | opaque Yjs update |
| `byte_size` | `INTEGER` | NOT NULL | 快速配额/统计，使用 CHECK 保证为正 |
| `checksum` | `BYTEA` | NOT NULL | update bytes 的 SHA-256，长度固定 32 bytes |
| `created_at` | `TIMESTAMPTZ(3)` | NOT NULL | 提交时间 |

约束与索引：

- `UNIQUE (workspace_id, document_id, server_seq)`：服务端序号不重复。
- `UNIQUE (workspace_id, document_id, client_instance_id, client_seq)`：网络重发 exactly-once effect。
- `INDEX (workspace_id, document_id, created_at)`：保留策略与排查。
- `CHECK (client_seq > 0 AND server_seq > 0 AND byte_size > 0)`。
- `byte_size = OCTET_LENGTH(update_bytes)` 由写入代码校验；数据库集成测试验证上限。
- 命中客户端幂等唯一键时读取并返回原 `server_seq`，ACK 标记为 `DUPLICATE`；不得再次广播为新 operation。

### 4.3 `document_snapshot`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 快照 ID |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `document_id` | `BIGINT` | NOT NULL | 文档 |
| `last_server_seq` | `BIGINT` | NOT NULL | 快照覆盖的 watermark |
| `schema_version` | `INT` | NOT NULL | Tiptap/Y.Doc schema 版本 |
| `yjs_state_bytes` | `BYTEA` | NULL | R0.2 小快照直接存 PostgreSQL |
| `object_key` | `VARCHAR(512)` | NULL | Phase 7 后大快照的 S3 key |
| `state_vector_bytes` | `BYTEA` | NULL | Yjs state vector，用于诊断/增量 |
| `byte_size` | `BIGINT` | NOT NULL | payload 大小 |
| `checksum` | `BYTEA` | NOT NULL | payload SHA-256，长度固定 32 bytes |
| `materialized_hash` | `BYTEA` | NULL | 规范化文档 JSON hash |
| `status` | `VARCHAR(16)` | NOT NULL | `VERIFYING/VALID/INVALID` |
| `created_at/verified_at` | `TIMESTAMPTZ(3)` | NOT NULL/NULL | 生命周期 |

约束与索引：

- `UNIQUE (workspace_id, document_id, last_server_seq)`。
- `INDEX (workspace_id, document_id, status, last_server_seq DESC)`。
- `CHECK ((yjs_state_bytes IS NOT NULL) <> (object_key IS NOT NULL))`，payload 只能在一个位置。
- 只有重新加载并校验成功的 `VALID` 快照才能被 `current_snapshot_id` 指向。
- 清理 operation 前至少保留两个 `VALID` 快照，并确认较新快照可独立恢复。

### 4.4 `document_projection`

`collab-codec-service` 异步输出的可重建投影；codec 不直接写库，由 Java collaboration/document service 验证返回并持久化。

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `document_id` | `BIGINT` | PK | 文档 |
| `workspace_id` | `BIGINT` | NOT NULL | 租户 |
| `source_server_seq` | `BIGINT` | NOT NULL | 投影对应正文版本 |
| `schema_version` | `INT` | NOT NULL | 物化 schema |
| `document_json` | `JSONB` | NULL | 规范化 ProseMirror JSON |
| `plain_text` | `TEXT` | NULL | 搜索/预览文本 |
| `content_hash` | `BYTEA` | NOT NULL | 物化内容 hash |
| `status` | `VARCHAR(16)` | NOT NULL | `READY/INVALID/STALE` |
| `updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 更新时间 |

更新条件必须是 `incoming source_server_seq >= current source_server_seq`。它不是正文写入入口，删掉后可由 snapshot + op log 重建。

### 4.5 `document_named_version`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 业务版本 ID |
| `workspace_id/document_id` | `BIGINT` | NOT NULL | 租户与文档 |
| `name` | `VARCHAR(120)` | NOT NULL | 用户可见名称 |
| `snapshot_id` | `BIGINT` | NOT NULL | 指向不可变 VALID snapshot |
| `server_seq` | `BIGINT` | NOT NULL | 创建时 watermark |
| `created_by/created_at` | `BIGINT`/`TIMESTAMPTZ(3)` | NOT NULL | 审计 |

索引：`UNIQUE (workspace_id, document_id, id)`、`INDEX (workspace_id, document_id, created_at DESC, id DESC)`。命名可重复。

### 4.6 `comment` 与 `comment_anchor`

`comment`：

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `id` | `BIGINT` | PK | 评论/回复 ID |
| `workspace_id/document_id` | `BIGINT` | NOT NULL | 租户与文档 |
| `thread_id` | `BIGINT` | NOT NULL | 根评论 ID；根评论等于自身 ID |
| `parent_id` | `BIGINT` | NULL | 回复目标 |
| `author_user_id` | `BIGINT` | NOT NULL | 作者 |
| `body` | `TEXT` | NOT NULL | 评论内容 |
| `status` | `VARCHAR(16)` | NOT NULL | `OPEN/RESOLVED/DELETED` |
| `created_at/updated_at` | `TIMESTAMPTZ(3)` | NOT NULL | 时间 |
| `row_version` | `BIGINT` | NOT NULL DEFAULT 0 | 乐观锁 |

`comment_anchor`（只给根评论一行）：

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `comment_id` | `BIGINT` | PK | 根评论 |
| `workspace_id/document_id` | `BIGINT` | NOT NULL | 租户与文档 |
| `block_id` | `VARCHAR(64)` | NULL | 定位提示，不是外键 |
| `anchor_start` | `BYTEA` | NOT NULL | 编码后的 Y.RelativePosition |
| `anchor_end` | `BYTEA` | NOT NULL | 编码后的 Y.RelativePosition |
| `quoted_text` | `VARCHAR(1000)` | NULL | 无法还原时的上下文 |
| `anchor_status` | `VARCHAR(16)` | NOT NULL | `ACTIVE/ORPHANED` |
| `source_server_seq` | `BIGINT` | NOT NULL | 创建锚点时看到的版本 |

索引：`comment INDEX (workspace_id, document_id, thread_id, created_at, id)`；`comment_anchor INDEX (workspace_id, document_id, block_id)`。不能用普通字符 offset 代替 relative position。

---

## 5. Phase 6：Outbox、消费幂等、任务和通知

### 5.1 `outbox_event`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `event_id` | `UUID` | PK | 全局事件 ID |
| `workspace_id` | `BIGINT` | NULL | 全局事件可为空 |
| `aggregate_type` | `VARCHAR(40)` | NOT NULL | 聚合类型 |
| `aggregate_id` | `VARCHAR(80)` | NOT NULL | 聚合 ID 文本 |
| `aggregate_version` | `BIGINT` | NOT NULL | 防乱序版本 |
| `event_type` | `VARCHAR(80)` | NOT NULL | 事件类型 |
| `schema_version` | `INT` | NOT NULL | payload schema |
| `payload_json` | `JSONB` | NOT NULL | 事件数据 |
| `trace_id` | `VARCHAR(64)` | NULL | 链路关联 |
| `status` | `VARCHAR(16)` | NOT NULL | `PENDING/PUBLISHING/SENT/FAILED` |
| `attempt_count` | `INT` | NOT NULL DEFAULT 0 | 发布次数 |
| `next_attempt_at` | `TIMESTAMPTZ(3)` | NOT NULL | 下次尝试 |
| `created_at/published_at` | `TIMESTAMPTZ(3)` | NOT NULL/NULL | 生命周期 |

索引：`INDEX (status, next_attempt_at, created_at)`、`INDEX (aggregate_type, aggregate_id, aggregate_version)`。业务变更和 outbox insert 必须在同一事务。

### 5.2 `consumed_event`

| 字段 | 类型 | 空值/默认 | 含义 |
|---|---|---|---|
| `consumer_group` | `VARCHAR(80)` | PK part | 消费组 |
| `event_id` | `UUID` | PK part | 事件 ID |
| `aggregate_version` | `BIGINT` | NULL | 诊断与防乱序 |
| `consumed_at` | `TIMESTAMPTZ(3)` | NOT NULL | 首次成功时间 |

`PRIMARY KEY (consumer_group, event_id)`。幂等记录必须与消费者本地业务写入同事务；不能先记幂等再处理业务。

### 5.3 工作管理最小表

`task` 核心字段：`id`、`workspace_id`、`document_id NULL`、`block_id NULL`、`title`、`description`、`status`、`priority`、`due_at NULL`、`created_by`、通用审计列；索引 `(workspace_id,status,due_at,id)` 与 `(workspace_id,document_id,block_id)`。

`task_assignee` 核心字段：`workspace_id`、`task_id`、`user_id`、`assigned_at`；主键 `(workspace_id,task_id,user_id)`，并索引 `(workspace_id,user_id,task_id)`。

`notification` 核心字段：`id`、`workspace_id`、`recipient_user_id`、`type`、`payload_json`、`source_event_id`、`read_at NULL`、`created_at`；唯一键 `(recipient_user_id,source_event_id,type)` 防重复，索引 `(recipient_user_id,read_at,created_at DESC,id DESC)`。

---

## 6. Phase 7：文件模型

### 6.1 表与字段草案

| 表 | 核心字段 | 关键约束/索引 |
|---|---|---|
| `file_blob` | `id BIGINT`、`workspace_id BIGINT`、`sha256 BYTEA`、`byte_size BIGINT`、`storage_provider VARCHAR(24)`、`bucket VARCHAR(128)`、`object_key VARCHAR(512)`、`status VARCHAR(16)`、`ref_count BIGINT`、`created_at` | `UNIQUE(workspace_id,sha256,byte_size)`；`UNIQUE(storage_provider,bucket,object_key)`；秒传不跨租户泄露 |
| `file_object` | `id BIGINT`、`workspace_id`、`blob_id`、`original_name VARCHAR(255)`、`declared_mime VARCHAR(128)`、`detected_mime VARCHAR(128)`、`status`、`created_by`、审计列 | `UNIQUE(workspace_id,id)`；`INDEX(workspace_id,created_by,created_at DESC,id DESC)` |
| `multipart_upload` | `id UUID`、`workspace_id`、`provider_upload_id VARCHAR(255)`、`object_key`、`expected_size`、`expected_sha256 BYTEA NULL`、`status`、`expires_at`、`created_by`、审计列 | `UNIQUE(storage_provider,provider_upload_id)`；`INDEX(status,expires_at)`；状态仅 `INIT/UPLOADING/COMPLETED/ABORTED` |
| `multipart_part` | `upload_id UUID`、`part_number INT`、`etag VARCHAR(255)`、`byte_size BIGINT`、`checksum BYTEA NULL`、`uploaded_at` | `PRIMARY KEY(upload_id,part_number)` |
| `file_reference` | `id BIGINT`、`workspace_id`、`file_object_id`、`owner_type VARCHAR(24)`、`owner_id VARCHAR(80)`、`block_id NULL`、`created_at` | `UNIQUE(workspace_id,file_object_id,owner_type,owner_id,block_id)`；`INDEX(workspace_id,owner_type,owner_id)` |

对象删除必须先确认没有有效 `file_reference`，再经过延迟删除窗口；`ref_count` 是加速字段，定期与引用表对账，不能在不核验引用的情况下单独决定删除。

---

## 7. Phase 9：预约模型

| 表 | 核心字段 | 关键约束/索引 |
|---|---|---|
| `reservation_resource` | `id`、`workspace_id`、`name`、`type`、`status`、审计列 | `UNIQUE(workspace_id,id)`；`INDEX(workspace_id,type,status,id)` |
| `reservation_campaign` | `id`、`workspace_id`、`resource_id`、`name`、`starts_at`、`ends_at`、`hold_seconds`、`status`、审计列 | `INDEX(workspace_id,status,starts_at,id)`；检查起止时间 |
| `reservation_inventory` | `campaign_id`、`workspace_id`、`total`、`confirmed`、`row_version`、`updated_at` | PK `campaign_id`；检查 `0 <= confirmed <= total` |
| `reservation_request` | `request_id UUID`、`workspace_id`、`campaign_id`、`user_id`、`idempotency_key VARCHAR(128)`、`hold_token UUID NULL`、`status`、`failure_code NULL`、审计时间 | `UNIQUE(workspace_id,campaign_id,user_id)`；`UNIQUE(workspace_id,idempotency_key)`；索引 `(status,updated_at)` |
| `reservation_order` | `id`、`workspace_id`、`campaign_id`、`user_id`、`request_id`、`status`、`confirmed_at`、`cancelled_at NULL` | `UNIQUE(workspace_id,campaign_id,user_id)`；`UNIQUE(request_id)` |
| `reservation_compensation` | `id`、`workspace_id`、`request_id`、`type`、`status`、`attempt_count`、`next_attempt_at`、`last_error NULL` | `UNIQUE(request_id,type)`；`INDEX(status,next_attempt_at,id)` |

Redis Lua 产生的 hold 不是最终订单。任何 hold 最终必须变成 `CONFIRMED`、`EXPIRED`、`CANCELLED` 或进入可观察的补偿状态；对账任务比较 Redis、`reservation_inventory` 和订单事实。

---

## 8. 租户隔离规则

### 8.1 数据库层

1. 除 `app_user`、`user_credential`、`refresh_session` 和租户根 `workspace` 外，所有租户资源显式携带 `workspace_id`。
2. 父表提供 `UNIQUE(workspace_id,id)`；同一 schema 内的子表优先使用复合外键 `(workspace_id,parent_id)`，阻止跨 Workspace 误关联。
3. 唯一业务约束通常以 `workspace_id` 开头；全局 token/hash 等安全标识除外。
4. 服务拆分后不建跨 schema 外键；拥有者服务通过 API/事件维护引用，定期做孤儿检查。
5. 每个服务使用独立数据库账号，只授予自有 schema 权限。

### 8.2 Java 代码层

- `workspaceId` 来自已认证上下文和已校验的路由资源，不能直接相信请求 body。
- Repository 方法必须显式接收 `WorkspaceId`，禁止只提供 `findById(id)` 这类容易越权的接口；全局表除外。
- 更新/删除 SQL 使用 `WHERE workspace_id = ? AND id = ? AND row_version = ?`。
- 对不存在和跨租户资源统一返回不可枚举的 `404`；安全审计日志单独记录真实原因。
- MyBatis 拦截器可做防漏条件的辅助检查，但不能代替显式 SQL 和集成测试。

### 8.3 必测的越权用例

- A Workspace 用户拿 B Workspace 的 document/comment/file/task ID 查询、更新和归档。
- 修改 path 中的 `workspaceId`，body 保持原 documentId。
- 使用旧权限缓存或旧 WS ticket 在撤权后继续编辑。
- 通过文件 hash、搜索结果、通知 payload 推断其他租户资源。
- operation、snapshot、projection 写入不一致的 `(workspace_id,document_id)`。

---

## 9. ER 图

### 9.1 核心控制面与协作面

```mermaid
erDiagram
    APP_USER ||--|| USER_CREDENTIAL : has
    APP_USER ||--o{ REFRESH_SESSION : opens
    APP_USER ||--o{ WORKSPACE_MEMBER : joins
    WORKSPACE ||--o{ WORKSPACE_MEMBER : contains
    WORKSPACE ||--o{ WORKSPACE_INVITATION : issues
    WORKSPACE ||--o{ DOCUMENT : owns
    DOCUMENT ||--o{ DOCUMENT_PERMISSION : overrides
    DOCUMENT ||--|| DOCUMENT_STREAM_HEAD : has
    DOCUMENT ||--o{ DOCUMENT_OPERATION_BATCH : appends
    DOCUMENT ||--o{ DOCUMENT_SNAPSHOT : snapshots
    DOCUMENT ||--o| DOCUMENT_PROJECTION : projects
    DOCUMENT ||--o{ DOCUMENT_NAMED_VERSION : versions
    DOCUMENT_SNAPSHOT ||--o{ DOCUMENT_NAMED_VERSION : pins
    DOCUMENT ||--o{ COMMENT : discusses
    COMMENT ||--o| COMMENT_ANCHOR : anchors

    APP_USER {
        bigint id PK
        varchar email_normalized UK
        varchar status
    }
    WORKSPACE {
        bigint id PK
        bigint owner_user_id
        bigint permission_version
    }
    WORKSPACE_MEMBER {
        bigint id PK
        bigint workspace_id FK
        bigint user_id FK
        varchar role
        bigint permission_version
    }
    DOCUMENT {
        bigint id PK
        bigint workspace_id FK
        varchar title
        varchar status
        bigint row_version
    }
    DOCUMENT_STREAM_HEAD {
        bigint document_id PK
        bigint workspace_id
        varchar owner_node_id
        bigint owner_epoch
        bigint last_server_seq
        bigint current_snapshot_id
    }
    DOCUMENT_OPERATION_BATCH {
        bigint id PK
        bigint document_id
        bigint server_seq UK
        uuid client_instance_id UK
        bigint client_seq UK
        bytea update_bytes
    }
    DOCUMENT_SNAPSHOT {
        bigint id PK
        bigint document_id
        bigint last_server_seq UK
        varchar status
        bytea checksum
    }
    DOCUMENT_PROJECTION {
        bigint document_id PK
        bigint source_server_seq
        jsonb document_json
        text plain_text
    }
    COMMENT {
        bigint id PK
        bigint document_id
        bigint thread_id
        text body
    }
    COMMENT_ANCHOR {
        bigint comment_id PK
        bytea anchor_start
        bytea anchor_end
        varchar block_id
    }
```

### 9.2 后续业务扩展

```mermaid
erDiagram
    WORKSPACE ||--o{ TASK : owns
    DOCUMENT ||--o{ TASK : references
    TASK ||--o{ TASK_ASSIGNEE : assigns
    APP_USER ||--o{ TASK_ASSIGNEE : receives
    WORKSPACE ||--o{ FILE_OBJECT : owns
    FILE_BLOB ||--o{ FILE_OBJECT : backs
    FILE_OBJECT ||--o{ FILE_REFERENCE : referenced_by
    RESERVATION_RESOURCE ||--o{ RESERVATION_CAMPAIGN : schedules
    RESERVATION_CAMPAIGN ||--|| RESERVATION_INVENTORY : controls
    RESERVATION_CAMPAIGN ||--o{ RESERVATION_REQUEST : receives
    RESERVATION_REQUEST ||--o| RESERVATION_ORDER : creates
    RESERVATION_REQUEST ||--o{ RESERVATION_COMPENSATION : repairs
```

---

## 10. Flyway 迁移顺序

初期模块化单体使用数据库 `concordia_cloud_cowork` 下的 `core` schema 和一套 Flyway 历史；连接角色只拥有 `core` schema 所需权限。文件名示例：

| 迁移 | 阶段 | 内容 |
|---|---|---|
| `V001__create_identity_tables.sql` | Phase 1 | user、credential、refresh session |
| `V002__create_workspace_tables.sql` | Phase 1 | workspace、member |
| `V003__create_workspace_invitations.sql` | Phase 1 | invitation |
| `V004__create_document_metadata_tables.sql` | Phase 1 | document、document_permission |
| `V005__create_collaboration_stream.sql` | Phase 4 | stream_head、operation 与 fencing 约束 |
| `V006__create_snapshot_and_projection.sql` | Phase 4 | snapshot、projection、snapshot pointer |
| `V007__create_comments_and_versions.sql` | Phase 4 | named version、comment、anchor |
| `V008__create_outbox_and_consumer_dedupe.sql` | Phase 6 | outbox、consumed_event |
| `V009__create_tasks_and_notifications.sql` | Phase 6 | task、assignee、notification |
| `V010__create_file_tables.sql` | Phase 7 | blob、file、multipart、reference |
| `V011__create_reservation_tables.sql` | Phase 9 | resource、campaign、inventory、request、order、compensation |

规则：

- 已在共享环境执行的版本迁移不可修改；修正通过新版本迁移完成。
- 一个迁移只承担一个可回滚思考单元，DDL 与数据回填分开。
- 大表变更加“expand → backfill → switch reads/writes → contract”步骤，不在一个部署中直接删列。
- 每次迁移在空库和“上一版本有代表性数据”的数据库上各跑一次。
- 测试必须验证唯一键的真实冲突、复合租户外键、CHECK 和关键查询 `EXPLAIN ANALYZE`。
- 不用 Hibernate/MyBatis 自动建表，不使用 `latest` schema dump 替代历史。

### 10.1 Phase 8 拆库时怎么办

不要把同一批 Flyway migration 同时交给多个服务执行。推荐顺序：

1. 冻结表的所有者，记录 ADR。
2. 新服务创建独立 schema 和专属 DB user；以明确的 baseline migration 创建目标结构。
3. 使用一次性、可校验的数据复制任务回填，比较行数与 checksum。
4. 旧服务先停止写该聚合，再切换 API/事件；必要时短期双读做比对，不长期双写。
5. 稳定一个发布窗口后，旧 schema 只读，再通过独立 contract migration 清理。

目标所有权：

| 服务 | 拥有的数据 |
|---|---|
| identity-service | user、credential、refresh_session |
| workspace-service | workspace、member、invitation |
| document-service | document metadata、permission、comment、task |
| collaboration-service | stream_head、operation、snapshot、projection |
| file-service | file/multipart/reference |
| reservation-service | reservation 聚合 |
| 各业务服务自身 | 自己的 outbox；各消费者自己的 consumed_event |

---

## 11. 生命周期、清理与容量注意事项

- `refresh_session`：到期并超过安全审计窗口后分批清理；family reuse 证据保留更久。
- `document_operation_batch`：只有新快照已验证且至少两个 VALID 快照可用时，才能推进 `min_retained_server_seq` 并分批清理旧日志。
- `document_snapshot`：不能直接覆盖；快照不可变，状态转换可变。INVALID 快照保留排障窗口后清理。
- `outbox_event`：SENT 事件按审计策略归档；PENDING/FAILED 永不静默删除。
- `consumed_event`：保留期必须长于 broker 最大重放/业务补偿窗口。
- `multipart_upload`：过期会话先调用 provider abort，再把状态置为 ABORTED；任务可重入。
- 日志清理使用主键/keyset 小批量执行，记录扫描水位、耗时和删除行数，避免大事务。
- `document_operation_batch` 是最先增长的大表；在真实数据与查询计划证明需要前，不提前分库分表。先验证复合索引、批量 append、snapshot 周期和归档。

---

## 12. 每阶段数据验收门

### Phase 1

- 空库 Flyway 一次完成，重复启动无变化。
- refresh token reuse 会撤销 family。
- Workspace A 无法通过任何 ID 读取/修改 Workspace B 数据。
- 唯一索引在并发邀请、重复加入时给出确定结果。

### Phase 4

- commit 前 kill owner：无 ACK，重发后只产生一行。
- commit 后 ACK 前 kill owner：重发命中幂等键并返回原 `server_seq`。
- 从 snapshot + operations 恢复出的 materialized hash 与崩溃前一致。
- 损坏 update/snapshot 会触发 checksum 错误和 `QUARANTINED`，不能跳过。

### Phase 5

- 旧 epoch owner 的条件更新影响 0 行，并增加 stale fencing 指标。
- 两个 owner 竞争时只允许一个 lease 成功。
- 数据库时间与应用时钟偏差不影响 lease 正确性。

### Phase 6～7 与 Phase 9

- 重复/乱序事件不会让旧 projection 覆盖新 projection。
- 文件 hash 不泄露跨租户对象存在性，引用存在时不会删 blob。
- 10,000 请求竞争 100 库存时 `confirmed <= total`，同用户最多一个成功订单。

---

## 13. 编码前仍需用 ADR 固定的事项

1. BIGINT ID 生成器的具体实现与时钟回拨策略。
2. 邮箱规范化的精确定义，以及未来多身份提供商如何扩展。
3. snapshot 从 PostgreSQL `BYTEA` 迁往 S3 的字节阈值。
4. operation 保留窗口按时间、数量和字节三者如何组合。
5. Phase 8 真实服务边界；在出现独立扩缩容/发布/所有权需求前不提前拆表。

这些未决项不影响 Phase 1 起步，但一旦选定，必须通过 ADR 和迁移记录，而不是只改 Java 实体类。
