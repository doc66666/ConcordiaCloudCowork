# ConcordiaCloudCowork 微服务渐进式演进计划

> 状态：Draft / 执行基线  
> 适用版本：R0.1–R1.0  
> 最后更新：2026-09-16  
> 配套文档：[架构基线](03-architecture.md) · [总调研与实施计划](../ConcordiaCloudCowork-调研与实施计划.md)

## 1. 结论先行

ConcordiaCloudCowork **不会从十个空服务开始**。开发顺序是：

```text
先写清晰的模块
  → 完成单节点可靠协作
  → 分离实时连接层与协作计算层
  → 验证双节点 owner/fencing
  → 逐个增加或提取异步、文件、高竞争业务服务
  → 最后才拆控制面 core-service
```

推荐的服务演进顺序：

| 顺序 | 里程碑 | 变化 |
|---:|---|---|
| 0 | E0 | `core-service` 模块化单体 + 单进程 `collaboration-service` + 窄职责 codec |
| 1 | E1 | 不拆服务，先完成 operation log、ACK、重连、snapshot |
| 2 | E2 | 从 `collaboration-service` 提取 `realtime-gateway` |
| 3 | E3 | `collaboration-service` 双实例化，加入 lease、epoch、fencing、Nacos |
| 4 | E4 | 把 codec 从开发工具提升为可治理的内部服务，但不加 Java 包裹层 |
| 5 | E5 | 新增 `search-service`，验证 Outbox + RocketMQ + 可重建投影 |
| 6 | E6 | 新增 `file-service`，隔离对象存储和大文件生命周期 |
| 7 | E7 | 新增 `reservation-service`，隔离高竞争负载和补偿状态机 |
| 8 | E8 | 从 core 提取 `identity-service` |
| 9 | E9 | 从 core 提取 `workspace-service` |
| 10 | E10 | 从 core 提取 `document-service`，退休空壳 core |

`search/file/reservation` 是在功能进入项目时直接形成的边界，不需要先把它们塞进 core 再表演一次拆分。`identity/workspace/document` 则先在 core 内以模块存在，只有在主线稳定后才逐个提取。

任何阶段都允许停下来。做到 E3 已经能够有力展示 Java、Netty、微服务通信和分布式正确性；服务数量不是 R1.0 的强制 KPI。

## 2. 为什么必须先模块化单体

项目早期最大风险不是“服务不够多”，而是领域、协议和可靠性模型仍在变化。如果此时拆服务，会同时承担：

- 业务边界变化；
- 网络失败、超时和重试；
- 多仓/多进程调试；
- 数据迁移和最终一致性；
- 本地资源压力；
- 契约版本管理。

模块化单体让第一轮学习集中在 Spring Security、事务、PostgreSQL、权限、测试和领域边界上。一个模块只有在具备以下结构时，未来才容易提取：

```text
module
├─ api/             对其他模块暴露的命令、查询、DTO
├─ application/     用例编排
├─ domain/          聚合、不变量、领域服务
├─ infrastructure/  mapper、外部适配器
└─ internal/        禁止其他模块依赖
```

依赖检查规则：

- 其他模块只能依赖 `api`，不能引用 `infrastructure` 或 `internal`。
- 不共享 MyBatis mapper、数据库实体和事务上下文。
- 跨模块调用先走进程内接口；提取时把实现替换为 HTTP/gRPC client。
- 跨模块结果不依赖数据库 join；需要组合数据时由应用层组合。
- `shared-kernel` 只放协议 schema、观测约定和极少量稳定 value object。

## 3. 拆分门槛：满足条件才开始

每次提取前建立一份 ADR，并逐项回答：

### 3.1 边界成熟度

- [ ] 模块的入口用例和公开 DTO 已稳定至少一个里程碑。
- [ ] 模块可以在不访问其他模块 repository 的情况下完成核心用例。
- [ ] 数据 owner、写入者和事实源只有一个。
- [ ] 已列出同步接口、订阅事件和发布事件。
- [ ] 跨边界失败时有明确用户体验。

### 3.2 工程成熟度

- [ ] 原模块有单元测试、集成测试和关键端到端测试。
- [ ] OpenAPI/proto/event schema 已进入版本控制。
- [ ] 可观察到调用量、错误率、延迟、超时和队列积压。
- [ ] 调用端已具备超时、熔断、有限重试和幂等策略。
- [ ] 本地 Compose 可只启动本阶段需要的 profile。

### 3.3 拆分理由

至少有一个真实理由：

- 资源模型明显不同，例如 WebSocket 长连接与 REST 事务；
- 扩容维度不同，例如 codec CPU、搜索查询、热点协作节点；
- 故障需要隔离，例如 ES/S3 不应拖垮协作；
- 数据和安全边界清晰，例如身份凭证；
- 发布节奏或维护边界确实不同。

“简历需要更多微服务”不是拆分理由。

## 4. 每次迁移使用同一套方法

### 4.1 六阶段迁移法

```mermaid
flowchart LR
    A[1. 固化模块边界] --> B[2. 契约先行]
    B --> C[3. 建目标服务与数据 owner]
    C --> D[4. Shadow / 对比验证]
    D --> E[5. 单写者切流]
    E --> F[6. 观察后清理旧实现]
```

1. **固化模块边界**：先消灭跨模块 mapper、共享实体和隐式事务。
2. **契约先行**：定义 OpenAPI、gRPC proto 或事件 schema；消费者契约测试先行。
3. **建立目标服务**：复制的是行为，不是把旧 package 原样搬走；建立独立启动、健康检查、指标和权限。
4. **Shadow 验证**：查询可以双读对比但只返回旧结果；事件投影可以重建并比对 hash。
5. **单写者切流**：任意时刻只允许一个实现写事实数据。按租户或功能标志灰度，但不能让两个 writer 同时处理同一聚合。
6. **延迟清理**：观察窗口结束、回滚演练成功后，再删除旧模块、旧字段和兼容代码。

### 4.2 数据库先做逻辑隔离，再做物理隔离

第一轮提取不同时做“代码拆分 + PostgreSQL 实例搬迁”。建议：

```text
同一 PostgreSQL 实例
└─ database: concordia_cloud_cowork
   ├─ schema: identity
   ├─ schema: workspace
   ├─ schema: document
   ├─ schema: collaboration
   ├─ schema: file
   └─ schema: reservation
```

- 每个 schema 只有一个 owner 和一个专用数据库账号。
- 提取服务后，旧 core 不再写对应 schema；必要查询改走接口或投影。
- 服务稳定后，若容量/隔离有真实需要，再把 schema 搬到独立 PostgreSQL 实例。
- 禁止因位于同一实例就跨 schema join 或共享事务。

这种“两步走”保留了回滚能力：服务进程切回模块实现时仍访问同一 owner schema，不需要立即做双向数据同步。切换期间必须先停写/排空在途请求，再变更唯一 writer。

### 4.3 接口兼容规则

- REST 使用 `/api/v1`，新增字段必须向后兼容；删除或改变含义需要新版本。
- 内部 gRPC 字段只追加，不复用已废弃 field number。
- 事件有 `eventType + schemaVersion`，消费者至少兼容当前版与上一版。
- 数据库变更采用 expand-and-contract：先加可空/带默认字段，再发布写入，再回填，再切读取，最后删除。
- 对所有写接口明确 idempotency key 或业务唯一键。

### 4.4 统一回滚规则

切流前：

- 旧实现、旧路由和旧 schema 不删除；
- 新服务可通过 feature flag / Nacos 路由权重置零；
- 数据迁移必须有校验总数、分桶 checksum 和抽样详情。

切流后若回滚：

1. 停止接收该边界的新写请求。
2. 等待目标服务在途请求和 Outbox 排空，记录最后水位。
3. 校验事实表水位/版本。
4. 将唯一 writer 路由切回旧模块实现。
5. 恢复写入并监控错误率、延迟、重复键和事件水位。
6. 保留新服务数据供根因分析，不立即删除。

不能在不停写的情况下同时启用两个 writer。若无法证明旧实现认识切换后新增的数据格式，则只能向前修复，不能盲目回滚二进制。

## 5. E0：建立可拆的起步形态

### 5.1 部署单元

```mermaid
flowchart LR
    WEB[web] -->|REST| CORE[core-service\nJava 模块化单体]
    WEB <-->|WebSocket| COLLAB[collaboration-service\nJava]
    COLLAB -.compact/materialize.-> CODEC[collab-codec-service\nTypeScript]
    CORE --> DB[(PostgreSQL)]
    COLLAB --> DB
```

`collaboration-service` 此时把 Netty Gateway、DocumentSession 和 Single Writer 放在一个 Java 进程，是为了先验证协议，不代表它们属于同一长期边界。每个运行实例称为 collaboration node。codec 独立存在是由于 JVM 缺少成熟 Yjs 实现，而不是为了凑微服务数量。

### 5.2 core-service 模块和数据

| 模块 | 数据所有权 | 初始公开能力 |
|---|---|---|
| identity | user、credential、refresh session | register/login/refresh/logout/JWKS |
| workspace | workspace、member、invitation | Workspace CRUD、邀请、角色 |
| document | metadata、permission、named version | 文档 CRUD、列表、归档、权限 |
| authorization | 无独立事实表或只读投影 | 统一权限决策接口 |

### 5.3 实施步骤

1. 建 Maven 父工程和模块依赖规则。
2. 用 Flyway 创建按领域分组的表和索引。
3. 为模块公开接口写 ArchUnit 或等价依赖测试。
4. OpenAPI 先只覆盖已实现接口，不提前生成几十个空 endpoint。
5. 建 Testcontainers PostgreSQL 集成测试和跨 Workspace 越权测试。
6. codec 用固定地址或 Compose DNS 调用，暂不要求 Nacos。

### 5.4 验收

- core 内无跨模块 mapper 调用。
- Viewer/Editor/Admin/Owner 权限矩阵通过。
- 刷新令牌轮换与 reuse detection 通过。
- 两浏览器能够经 Java `collaboration-service` 协作。
- 删除 codec 后，基础 REST 仍可用；尚未启用 snapshot 时故障被明确报告。

### 5.5 回滚

E0 是基线，无服务迁移回滚。数据库迁移失败时只允许修复向前或在本地空库重建，禁止对有价值数据执行破坏性 reset。

## 6. E1：不拆服务，先完成可靠协作

### 6.1 为什么这一阶段禁止拆

在 operation log、幂等键、ACK 时机、重连和 snapshot 尚未稳定前拆 Gateway，会把协议错误误诊为网络错误。先在单进程中把不变量证明清楚。

### 6.2 要完成的能力

- `document_stream_head`、`document_operation_batch`、`document_snapshot`。
- `(documentId, clientInstanceId, clientSeq)` 唯一去重。
- 持久化后 ACK，ACK 丢失重发返回原 `serverSeq`。
- `JOIN(lastSeenServerSeq)`、catch-up buffer、`SYNCED(H)` 和 `RESYNC_REQUIRED`。
- outbound byte budget、presence 覆盖、慢客户端断开。
- 快照生成、二次校验、崩溃恢复、坏文档隔离。
- 权限撤销影响存量 WebSocket。

### 6.3 数据所有权

协作表从第一天逻辑归属 `collaboration`，即使它们与 core 表位于同一 PostgreSQL 实例。core 不能直接读写 operation 或 snapshot。

### 6.4 验收门

- 注入“提交前 kill”“提交后 ACK 前 kill”“ACK 丢失”三类故障。
- 已 ACK 更新丢失为 0，重复存储效果为 0。
- codec 停机不阻断实时 update 落库。
- 恢复时间、回放条数、snapshot age 已有指标。

只有通过以上验收才进入 E2。

## 7. E2：第一个真正拆分——Realtime Gateway

### 7.1 拆分理由

Gateway 的资源模型是大量长连接、ByteBuf、EventLoop、本地 fan-out 和背压；Collaboration Node 的资源模型是文档 owner、数据库事务、会话恢复和顺序执行。两者扩容和故障边界不同，是最有价值的第一次拆分。

### 7.2 前置条件

- E1 全部验收通过。
- WebSocket 外部帧已版本化。
- Gateway handler 与 DocumentSession 之间已有进程内接口，未直接调用 mapper。
- 每个帧都可携带 `connectionId/documentId/clientInstanceId/clientSeq`。
- 有覆盖加入、更新、离开、重连、慢连接的端到端测试。

### 7.3 目标边界

| 服务 | 拥有 | 不拥有 |
|---|---|---|
| realtime-gateway | 连接、ticket、协议解析、队列、本地订阅与 fan-out | op 表、`serverSeq`、owner lease |
| collaboration-service | DocumentSession、owner、去重、持久化、恢复、广播到 Gateway | 浏览器 socket、外部 TLS |

Gateway 无业务数据库。Collaboration Node 独占 `collab_collaboration` schema。

### 7.4 初始内部接口

定义一个版本化 gRPC 双向流，消息族至少包含：

```text
GatewayHello / GatewayHeartbeat
OpenConnection / CloseConnection
JoinDocument / LeaveDocument
ClientUpdate / ClientPresence
JoinResult / Ack / DocumentBroadcast
PermissionChanged / Redirect / NotOwner / ResyncRequired
```

内部消息保留外部 `operationId`，便于跨进程 trace。presence 与 update 使用不同优先级和背压策略。

### 7.5 迁移步骤

1. 在单进程内把 Gateway 和 Collaboration 之间的调用改成明确的 port。
2. 定义 proto 和契约测试，先做 loopback/in-process adapter。
3. 新建 Java `realtime-gateway`，只迁移 Netty handler、ticket、连接队列和本地 fan-out。
4. Collaboration Node 暴露 gRPC stream；先只启动一个实例。
5. 在测试环境同时运行“同进程 adapter”和“gRPC adapter”，执行相同用例对比 ACK、广播和错误码。
6. 灰度让一个测试租户走新 Gateway，其余仍走旧端口。
7. 观察连接数、stream reconnect、queue bytes、ACK P95/P99 和错误率。
8. 全量切换后保留旧入口一个观察窗口，再删除旧 Netty 外部入口。

### 7.6 验收

- 杀死 Gateway，只影响其本机连接；重连后不丢 pending update。
- Collaboration 重启时 Gateway 不无限排队，并向客户端给出可恢复错误。
- owner 对每个订阅 Gateway 只发送一份 update，由 Gateway 本地 fan-out。
- gRPC 流断开重连不会重复注册连接或泄漏 DocumentSession。
- EventLoop 上无 JDBC、阻塞 gRPC 等待或 codec 调用。

### 7.7 回滚

- 切回旧 `collaboration-service` 外部 WebSocket 端口。
- 停止新 Gateway 接入并等待连接自然重连；不迁移 socket 本身。
- Collaboration 数据库没有搬迁，因此事实数据无需回滚。
- proto 与新 Gateway 代码保留供排查，不删除 operation。

## 8. E3：Collaboration Node 双实例、Nacos 与 Fencing

### 8.1 前置条件

- E2 在单 Collaboration Node 下稳定。
- Gateway 可处理 `NOT_OWNER/REDIRECT` 并刷新路由。
- 恢复算法能从 VALID snapshot + operations 构建 READY session。
- 所有耐久写入口都可以携带并校验 `ownerEpoch`。

### 8.2 数据库所有权

`collaboration-service` 继续独占：

```text
document_stream_head
document_operation_batch
document_snapshot
document_projection
collaboration_outbox_event
```

Nacos 不拥有文档路由数据；Redis 不拥有 lease；PostgreSQL 的 stream head 是 fencing 仲裁点。

### 8.3 服务接口

- Nacos：节点注册和健康实例发现。
- Gateway → Collaboration：原 gRPC stream。
- Owner acquisition：Collaboration Node 内部通过 PostgreSQL CAS，不是远程“锁服务”。
- 可选管理接口：只读 owner/session/epoch 诊断，不允许人工直接篡改 epoch。

### 8.4 迁移步骤

1. 单节点先接入 Nacos，验证注册、摘除、Nacos 重启后的重注册。
2. Gateway 使用 rendezvous hashing 选择候选节点，但仍只有一个节点。
3. 实现数据库 lease 获取、续期、安全余量停止写和 epoch 条件更新。
4. 为所有写路径加入 stale epoch 测试。
5. 启动第二个节点，先不接生产测试流量，验证恢复与 session 指标。
6. 按文档 ID 小比例启用双节点候选。
7. 注入 owner kill、网络隔离、GC pause、DB 连接中断和旧 owner 复活。
8. 故障演练通过后全量启用。

### 8.5 验收

- 同一文档数据库中同一时刻只有一个可写 epoch。
- 旧 owner 恢复后所有旧 epoch 写被拒绝并触发自身降级。
- 新 owner 在目标时间内恢复，且已 ACK 更新不丢失。
- Nacos 停机不影响已建立 Gateway stream 和当前 owner。
- Gateway 路由缓存过期时能通过 `NOT_OWNER` 自愈。

### 8.6 回滚

- 将第二节点权重置零并排空其 owner，恢复单节点候选。
- 保留 epoch/fencing 代码和字段；不能回滚到无 fencing 写入。
- Nacos 路由故障时可以配置固定单节点地址，但 owner 正确性仍由 PostgreSQL 保证。

## 9. E4：治理 collab-codec-service

### 9.1 定位

Codec 不是业务微服务，也不是 Java 核心的替代品。它是官方 Yjs 的无状态算法适配器。它之所以独立，是为了隔离语言生态、CPU/内存和崩溃风险。

### 9.2 前置条件

- compact/materialize 的输入输出与 checksum 已有测试向量。
- Java 已能在 codec 不可用时积压任务，不阻断热路径。
- 单次 payload 上限、超时和并发上限已经测量。

### 9.3 接口与数据

建议接口：

```text
Compact(baseSnapshot, updates, targetServerSeq, schemaVersion)
Materialize(snapshot, format)
Validate(snapshot, schemaVersion)
StateVector(snapshot)
Diff(snapshot, stateVector)
```

Codec 无数据库。需要处理大对象时使用临时 S3 key，key 由 Java 生成并限制权限/TTL；codec 不能建立自己的文档事实表。

### 9.4 迁移步骤

1. 固定 TypeScript、Node、Yjs 和 schema 版本。
2. 加入健康检查、并发/内存限制、结构化日志和 OpenTelemetry 传播。
3. 用官方/自建测试向量做跨版本兼容测试。
4. 通过 Nacos Node SDK 直接注册；不增加 Java proxy。
5. 启动两个实例，Java 侧做负载均衡、熔断和隔离线程池。
6. 关闭全部 codec，验证实时编辑正常；恢复后 backlog 追平。

### 9.5 验收与回滚

- 相同输入得到可验证的内容 hash；乱序/重复 update 仍收敛。
- 一个实例内存异常不会拖垮 Collaboration Node。
- Nacos 摘除后不再分配新任务。
- 回滚时将 codec 镜像退回已验证版本并重放任务；operation log 不需要修改。

## 10. E5：新增 Search Service

### 10.1 为什么在此时引入

搜索是第一个理想的异步投影：它能验证 Outbox、RocketMQ、幂等、乱序、防泄露和全量重建，同时搜索失败不应影响文档事实写入。

### 10.2 前置条件

- Codec 可以输出稳定的纯文本、标题和 block 摘要。
- Collaboration/Document 事实变更能在同一事务写 `outbox_event`。
- 权限变更有版本或事件，搜索结果可以二次鉴权。

### 10.3 数据所有权与接口

| 数据 | Owner |
|---|---|
| 文档内容、metadata、permission | collaboration/document |
| `outbox_event` | 产生事实的 Java 服务 |
| ES index、消费幂等表、reindex job 状态 | search-service |

初始接口：

```text
GET /api/v1/search/documents?q=&workspaceId=&cursor=
POST /internal/v1/search/reindex-jobs
GET /internal/v1/search/reindex-jobs/{id}
```

订阅事件：

```text
DocumentProjectionUpdated
DocumentArchived
DocumentPermissionChanged
WorkspaceMemberRemoved
```

### 10.4 迁移步骤

1. 建统一事件信封和 schema 兼容测试。
2. 在事实服务加入 Outbox，但先只记录不发布。
3. 建 Java Relay 发布 RocketMQ，验证重复发送和恢复。
4. Search Service 消费到测试索引，按 `(group,eventId)` 幂等、按 `aggregateVersion` 防乱序。
5. 全量 reindex，与 PostgreSQL 文档数量、分桶 checksum 和抽样内容比较。
6. 开启 shadow 查询，记录新旧/占位搜索差异，不返回新结果。
7. 接入 API Gateway，搜索结果逐条或批量做权限过滤。
8. 注入 MQ/ES 停机，验证 outbox 与消费积压可恢复。

### 10.5 验收

- ES 清空后可从事实源完全重建。
- 旧版本事件不能覆盖新文档。
- 已撤权用户不会因索引延迟看到文档内容。
- MQ/ES 停机时编辑和元数据修改仍成功。
- projection lag、consumer lag、retry、DLQ 均有告警。

### 10.6 回滚

- Gateway 暂时关闭搜索入口或返回明确“搜索维护中”。
- 停止 consumer；事实服务继续积累 Outbox。
- 丢弃并重建 ES 索引，不回滚事实数据库。
- 恢复后从记录水位或全量 reindex 追平。

## 11. E6：新增 File Service

### 11.1 拆分理由

文件有独立的上传状态机、S3 适配、预签名安全、配额、hash、病毒扫描和清理任务，且大字节流不应经过 core 或 Gateway。

### 11.2 前置条件

- 已定义 `ObjectStoragePort`，应用只依赖 S3 API。
- 本地 RustFS/S3 profile 可用。
- 已确定租户级 hash 复用策略，避免跨租户信息泄露。

### 11.3 数据所有权与接口

File Service 独占：

```text
file_object
file_blob
multipart_upload
multipart_part
file_reference
file_outbox_event
```

对象存储中的 key 也由 File Service 分配。其他服务只保存 `fileId`，不保存可长期使用的直链。

初始接口：

```text
POST /api/v1/files/multipart
POST /api/v1/files/multipart/{uploadId}/parts/{partNo}:sign
POST /api/v1/files/multipart/{uploadId}:complete
DELETE /api/v1/files/multipart/{uploadId}
GET /api/v1/files/{fileId}:download-url
POST /api/v1/files/{fileId}/references
DELETE /api/v1/files/{fileId}/references/{referenceId}
```

### 11.4 迁移步骤

1. 先实现独立 File Service 和专属 schema，不把文件表放 core。
2. 浏览器用预签名 URL 直传，服务只处理控制面。
3. complete 时校验 tenant/user、part ETag、总大小、MIME、hash 和状态转换。
4. 文档通过 `fileId` 建引用；先同步创建引用，后续可事件化。
5. 加入未完成 multipart 清理、孤儿 blob 对账和扫描事件。
6. 注入 S3 超时、complete 重复、part 缺失和清理任务重复。

### 11.5 验收

- 大文件字节不经过 Java 业务服务。
- complete 和 abort 幂等；状态不能从终态倒退。
- 用户不能读取其他 Workspace 的文件或借 hash 探测其存在。
- S3 短时不可用不影响编辑文本；文件接口返回可重试错误。
- orphan/multipart age 和存储错误已有指标。

### 11.6 回滚

- 暂停新上传入口，不删除已上传对象。
- 已有附件继续通过旧的已签发短期 URL 到期；下载可进入只读模式。
- 修复服务后按 DB 状态与 S3 inventory 对账，不用文档表猜测对象真相。

## 12. E7：新增 Reservation Service

### 12.1 拆分理由

预约是专门展示 Java 高并发、Redis Lua、MQ、幂等、补偿和对账的独立业务。它的流量尖峰和一致性模型与协作文档完全不同，适合隔离扩容。

### 12.2 前置条件

- 协作主线和搜索/文件已经稳定，避免并行引入多个复杂链路。
- 明确 `REQUESTED → HELD → CONFIRMED / EXPIRED / CANCELLED / COMPENSATING` 状态机。
- 已有统一鉴权、事件信封和可观测约定。

### 12.3 数据所有权与接口

Reservation Service 独占 `reservation_*` 表、Redis 活动库存 key 和自己的 Outbox。唯一索引至少覆盖：

```text
(campaign_id, user_id)
request_id
```

初始接口：

```text
POST /api/v1/reservation-campaigns/{id}/requests
GET /api/v1/reservation-requests/{requestId}
DELETE /api/v1/reservation-orders/{orderId}
GET /api/v1/reservation-campaigns/{id}/availability
```

写入必须要求 `Idempotency-Key`。

### 12.4 迁移步骤

1. 用纯 PostgreSQL 小并发版本验证领域状态机和唯一索引。
2. 加 Sentinel 活动维度限流。
3. 加 Redis Lua 原子检查重复、扣减、hold token 与过期。
4. 通过 Outbox/MQ 落库确认，消费者以 request ID 幂等。
5. 加延迟释放和周期对账；两者都可重复执行。
6. 最后再做 RocketMQ transaction message 对照实验，不替换主线后才评估。
7. 压测 10,000 请求竞争 100 名额，并记录硬件、时长、延迟、错误率。

### 12.5 验收

- confirmed 数量永不超过库存。
- 重复请求只产生一个业务结果。
- MQ 不可用、consumer 重启、延迟消息重复、DB 超时后能恢复。
- Redis 与 PostgreSQL 数量差异能被对账发现和修复。
- 压测不影响 Collaboration Node 的 ACK P99。

### 12.6 回滚

- 立即关闭新活动入口并保持查询可用。
- 已 HELD 请求由补偿/过期流程处理，不能直接清空 Redis。
- 以 PostgreSQL confirmed 事实和请求日志对账，修复 Redis 投影后再开放。

## 13. E8：从 core 提取 Identity Service

### 13.1 为什么到后期才拆

早期身份模块与 Workspace 开发频繁联调，提早远程化只会增加复杂度。到此时已有多个资源服务需要统一 JWT/JWKS，凭证数据也形成清晰安全边界，提取才有收益。

### 13.2 前置条件

- identity 模块没有直接读取 Workspace/Document 表。
- 资源服务均能本地校验 `iss/aud/exp/nbf/signature`。
- user ID 是稳定、不复用的全局标识。
- 登录、refresh rotation、reuse detection 和 JWKS rotation 有测试。

### 13.3 数据所有权与接口

Identity Service 独占：

```text
user
user_credential
refresh_session
signing_key_metadata
identity_outbox_event
```

接口：

```text
POST /api/v1/auth/register
POST /api/v1/auth/login
POST /api/v1/auth/refresh
POST /api/v1/auth/logout
GET  /.well-known/jwks.json
GET  /internal/v1/users/{id}/status
```

资源服务不在每次请求同步调用 identity；正常鉴权使用本地 JWT 验证。账号禁用通过短 token TTL + `UserDisabled` 事件加速生效。

### 13.4 迁移步骤

1. 将 core 中 identity 的公开 Java 接口固化为 OpenAPI。
2. 创建 Java Identity Service，先连接原 identity 专属 schema，使用专属账号。
3. 只对专用合成测试账号运行双实现契约测试；不得镜像真实登录流量，也不得复制或记录明文密码。
4. API Gateway 按测试用户/租户灰度 auth 路由。
5. 所有服务切换 JWKS issuer 配置，验证 key rotation。
6. 全量切换后 core 删除 credential 访问权限。
7. 观察至少一个 access token 最大生命周期，再删除 core 内 identity 实现。

### 13.5 验收

- Identity 停机时，已有未过期 access token 仍可被资源服务本地验证；新登录/刷新明确失败。
- refresh token 重放仍使 family 失效。
- JWKS 轮换期间新旧 key 有合理重叠，不造成全员登出。
- core 数据库账号不能读 credential 表。

### 13.6 回滚

- 停止新 refresh 请求数秒并排空在途事务。
- 将 Gateway auth 路由切回 core identity adapter；两者访问同一 owner schema但绝不并发写。
- 保持 issuer/key 不变，避免 token 全部失效。
- 若新版本改变了 token/session 数据格式且旧模块不兼容，则必须向前修复。

## 14. E9：从 core 提取 Workspace Service

### 14.1 前置条件

- Workspace 模块只通过稳定 user ID 引用身份，不查 credential/user 私有表。
- Membership、invitation、role change 的事务边界清楚。
- 权限版本与 `WorkspaceMemberChanged` 事件已定义。
- 文档模块不直接 join `workspace_member`，而是通过权限 port 或本地投影。

### 14.2 数据所有权与接口

Workspace Service 独占：

```text
workspace
workspace_member
workspace_invitation
workspace_outbox_event
```

接口：

```text
POST /api/v1/workspaces
GET  /api/v1/workspaces
GET  /api/v1/workspaces/{id}
POST /api/v1/workspaces/{id}/invitations
PATCH /api/v1/workspaces/{id}/members/{userId}
DELETE /api/v1/workspaces/{id}/members/{userId}
POST /internal/v1/authorization/check
```

事件：

```text
WorkspaceCreated
WorkspaceMemberChanged
WorkspaceMemberRemoved
WorkspacePermissionVersionChanged
```

高频权限判断优先使用带版本和短 TTL 的本地/Redis 缓存；敏感管理操作可同步确认。

### 14.3 迁移步骤

1. 清除 document → workspace repository 依赖。
2. 建 Java Workspace Service，连接 workspace 专属 schema。
3. 查询先做 shadow 对比，写请求仍由 core 唯一处理。
4. 启用事件投影，让 Collaboration/Document 获取 membership 变更。
5. 按 Workspace 灰度切换命令和查询；切换单个 Workspace 时排空其在途写。
6. 验证成员移除后 REST 和 WebSocket 权限都及时失效。
7. 全量后撤销 core 对 workspace schema 的写权限。

### 14.4 验收

- 跨 Workspace ID 枚举全部被拒绝。
- 重复邀请、角色更新、移除操作幂等。
- 权限事件延迟/丢失时短 TTL 复核最终生效。
- Workspace Service 短时不可用不会让缓存权限无限有效；敏感写 fail closed。

### 14.5 回滚

- 以 Workspace 为单位停止新写、排空、切回 core adapter。
- 保留事件 schema 和 permission version，不能回滚成长 TTL 无版本缓存。
- 同一 schema 仍只有一个 writer。

## 15. E10：从 core 提取 Document Service

### 15.1 边界说明

Document Service 拥有控制面的文档元数据和业务协作对象；Collaboration Node 拥有实时内容流。二者不是同一个服务：

| Document Service | Collaboration Node |
|---|---|
| title metadata、状态、permission、评论、命名版本 | owner、epoch、op log、snapshot、projection |
| REST 事务、列表、归档 | WebSocket 更新、ACK、恢复 |
| 中低 QPS 业务规则 | 长连接与热点文档 |

### 15.2 前置条件

- 文档元数据与实时内容的事实边界已有 ADR。
- 删除/归档文档通过事件驱动协作流状态变化，不跨库事务。
- 评论锚点使用 Y.RelativePosition bytes，并有 ORPHANED 降级。
- `DocumentPermissionChanged/DocumentArchived` 的消费者幂等。
- core 只剩 document 模块或少量可并入 Document Service 的控制面功能。

### 15.3 数据所有权与接口

Document Service 独占：

```text
document
document_permission
document_named_version
comment
comment_anchor
task（若此时范围内）
document_outbox_event
```

接口：

```text
POST /api/v1/workspaces/{workspaceId}/documents
GET  /api/v1/workspaces/{workspaceId}/documents
GET  /api/v1/documents/{id}
PATCH /api/v1/documents/{id}
DELETE /api/v1/documents/{id}
PUT  /api/v1/documents/{id}/permissions/{subjectId}
POST /api/v1/documents/{id}/comments
POST /api/v1/documents/{id}/versions
```

内部只读接口：

```text
CheckDocumentPermission(userId, documentId, action, knownVersion)
GetDocumentRoutingMetadata(documentId)
```

高频 Collaboration JOIN 不应每帧远程鉴权；JOIN/权限版本变化时检查，并以短 TTL 兜底。

### 15.4 迁移步骤

1. 把 Document 模块对 Workspace 的查询改为 port/权限投影。
2. 把 Collaboration 对 document mapper 的访问替换为权限接口和事件投影。
3. 创建 Java Document Service，连接 document 专属 schema。
4. 先 shadow 读取文档列表、详情和权限结果。
5. 以 Workspace 为灰度单元切换元数据命令；每个 Workspace 同时只有一个 writer。
6. 验证归档/权限事件能够驱动 Collaboration 关闭或降权已有会话。
7. 全量切换后撤销 core 对 document schema 的访问。
8. core 无剩余领域职责后停止部署，而不是保留一个永久转发壳。

### 15.5 验收

- 文档 CRUD、列表 cursor、评论、命名版本全部通过契约与越权测试。
- Document Service 停机时，已建立的协作会话只在权限缓存允许范围内短时继续；新 JOIN 和敏感操作 fail closed。
- 权限撤销在约定时间内影响存量连接。
- 删除/归档事件重复或乱序不会导致文档重新“复活”。
- core 停止后全系统无请求再依赖其地址或数据库账号。

### 15.6 回滚

- core document adapter 在观察窗口内保留但不接流量。
- 以 Workspace 停写、排空、确认 Outbox 水位后切回。
- 若 core 已正式退休且兼容窗口结束，采用向前修复，不临时复活过期实现。

## 16. 最终数据所有权地图

```mermaid
flowchart TB
    ID[Identity Service] --> IDDB[(identity schema)]
    WS[Workspace Service] --> WSDB[(workspace schema)]
    DOC[Document Service] --> DOCDB[(document schema)]
    COL[Collaboration Node] --> COLDB[(collaboration schema)]
    FILE[File Service] --> FILEDB[(file schema)]
    RES[Reservation Service] --> RESDB[(reservation schema)]
    SEARCH[Search Service] --> ES[(Elasticsearch)]
    FILE --> S3[(S3 storage)]

    DOC -->|Outbox events| MQ[(RocketMQ)]
    COL -->|Outbox events| MQ
    WS -->|Outbox events| MQ
    FILE -->|Outbox events| MQ
    RES -->|Outbox events| MQ
    MQ --> SEARCH
```

跨服务只传 ID、DTO 和版本化事件。数据库同实例不等于共享所有权。

## 17. 最终同步依赖与防级联原则

建议同步调用保持浅层：

```text
API Gateway → 目标资源服务
Realtime Gateway ↔ Collaboration Node
Collaboration Node → Document permission API（只在 JOIN/复核）
Java snapshot job → Codec Service（非实时热路径）
```

避免：

```text
Gateway → Document → Workspace → Identity → 另一个服务
```

具体规则：

- 身份正常校验使用 JWT 本地完成。
- 用户展示名等非关键数据使用事件投影，不在列表循环中远程查询。
- Membership 变化发布事件，Document/Collaboration 持有带版本短缓存。
- 聚合页面由 Gateway/BFF 并发调用少量服务，设置总 deadline。
- 远程调用不得持有数据库事务。
- 熔断只减少故障扩散，不代替正确的降级语义。

## 18. 每阶段都要留下的证据

每完成一次提取，提交以下内容：

```text
docs/adr/ADR-xxx-why-extract-*.md
backend/protocol/...             OpenAPI/proto/event schema
tests/contract/...               消费者/提供者契约
tests/chaos/...                  故障脚本
docs/benchmarks/...              拆分前后延迟与资源对比
docs/runbooks/...                故障、回滚、DLQ/积压处理
```

报告至少记录：

- 拆分前后的调用路径；
- 数据 owner 和唯一 writer；
- P50/P95/P99、错误率和资源占用；
- 新增失败模式及验证方法；
- 灰度与回滚演练结果；
- 是否真正解决了拆分理由。

## 19. 何时应该停止继续拆

出现以下任一情况，暂停提取新服务：

- E1 可靠性用例尚未全部通过；
- 上一个服务还没有故障演练或回滚演练；
- 本地 16 GB 环境已无法稳定运行当前 profile；
- 一个页面产生明显的同步调用瀑布；
- 数据 owner 说不清或需要共享事务；
- 只是把 controller/service/mapper 原样搬到新进程；
- 为新服务增加的运维代码多于其领域代码，但没有隔离或扩容收益；
- 项目已经能够展示目标能力，而继续拆分会推迟压测、文档和面试准备。

对本项目而言，**E3 是分布式实时主线的关键完成点，E5–E7 是中间件与业务证据，E8–E10 是微服务演进练习**。应按时间和学习收益决定是否全部完成，不把“十个进程同时启动”误当作架构成熟。

## 20. 开始执行时的最近行动

在写任何微服务代码前，先完成：

1. 创建 `core-service`，只建 identity/workspace/document 三个领域模块。
2. 为模块依赖写自动化约束。
3. 创建 collaboration 专属表的 Flyway 位置，但不急着拆数据库实例。
4. 在单进程 `collaboration-service` 中定义 Gateway port 与 Collaboration port。
5. 把外部协议、内部 DTO、数据 owner 和错误码写入初版接口文档。
6. 完成 E0、E1 的验收后，才创建 `realtime-gateway` 工程目录。

下一次准备新增服务时，先回到第 3 节检查门槛；门槛未满足，就继续改模块和测试，不创建新的 Spring Boot 启动类。
