# ConcordiaCloudCowork 架构基线

> 状态：Draft / 执行基线  
> 适用版本：R0.1–R1.0  
> 最后更新：2026-09-16  
> 上位文档：[ConcordiaCloudCowork-调研与实施计划](../ConcordiaCloudCowork-调研与实施计划.md)

## 1. 这份文档解决什么问题

这份文档定义 ConcordiaCloudCowork 在开发过程中的架构边界和不可破坏的不变量。它不是要求第一天部署最终架构，而是用同一组边界指导两个形态：

- **起步形态**：`core-service` 是控制面的模块化单体；实时连接、文档会话和单写者暂时位于同一个 Java 进程 `collaboration-service`；TypeScript `collab-codec-service` 是窄职责算法适配器。
- **目标形态**：根据真实的扩缩容、故障隔离和团队边界，逐步拆出 Java 微服务。每次只拆一个边界，并保留可回滚路径。

架构成功不以服务数量衡量，而以以下能力衡量：

1. 已 ACK 的更新不丢失，重复提交不重复生效。
2. 一个文档同一时刻只有一个有效 owner epoch。
3. owner 故障后能够由 snapshot + operation log 恢复。
4. 慢客户端、codec 故障、MQ/搜索故障不拖垮实时编辑热路径。
5. 数据所有权、接口契约、指标和故障演练都能被解释和复现。

## 2. 硬约束与架构不变量

### 2.1 技术与职责约束

- 所有业务服务、实时系统、持久化决定、权限决定、路由、重试、熔断和基础设施主控都使用 **Java 21**。
- Java 技术主线为 Spring Boot、Spring Cloud Alibaba、Netty、MyBatis、PostgreSQL、Redis、RocketMQ。
- 浏览器使用 React、Tiptap、Yjs 和 IndexedDB。
- `collab-codec-service` 使用 TypeScript 和官方 Yjs，只做 `merge / compact / materialize / validate / state-vector / diff`。
- codec 不接收浏览器连接，不签发 ACK，不分配 `serverSeq`，不持有 owner lease，不判断用户权限，也不成为任何业务事实源。
- 不为让 TypeScript 服务“看起来属于 Java 体系”增加纯转发 Java 包裹层。它可以直接注册 Nacos；Java 调用方仍负责超时、熔断、隔离与任务重试。
- RocketMQ 不进入实时更新的持久化与广播热路径。
- Nacos 负责服务发现和配置分发，不是 owner 归属或强一致协调的事实源。

### 2.2 一致性不变量

| 编号 | 不变量 | 实现位置 |
|---|---|---|
| INV-01 | ACK 只能在 operation batch 耐久提交后发送 | `collaboration-service` |
| INV-02 | `(documentId, clientInstanceId, clientSeq)` 全局唯一 | PostgreSQL 唯一索引 |
| INV-03 | 每次耐久写都校验当前 `ownerEpoch` | PostgreSQL 条件更新 / fencing |
| INV-04 | `serverSeq` 对单文档的耐久批次连续、单调 | `document_stream_head` |
| INV-05 | snapshot 只是恢复加速器，operation log 才是增量耐久事实 | collaboration 数据库 |
| INV-06 | 至少保留两个已验证 snapshot 后才可清理旧日志 | snapshot job |
| INV-07 | Elasticsearch、缓存、在线状态都是可丢失或可重建投影 | 各投影服务 |
| INV-08 | 跨服务不共享表、DAO、JPA/MyBatis 实体 | 服务边界 |
| INV-09 | 业务事务内不做不受控远程调用 | 应用服务 / Outbox |
| INV-10 | 文档权限撤销必须影响已建立的长连接 | 权限事件 + 短 TTL 复核 |

### 2.3 三种版本必须分开

- `Yjs state vector`：CRDT 内部时钟，用于计算差异。
- `serverSeq`：ConcordiaCloudCowork 为耐久操作批次分配的序号。
- `userVersion`：用户可见的命名版本。

任何接口、表字段或日志都不得用含糊的 `version` 同时表达三者。

## 3. 系统上下文

```mermaid
flowchart LR
    U[团队成员] -->|HTTPS / WebSocket| CX[ConcordiaCloudCowork]
    A[管理员] -->|成员、权限、资源管理| CX
    CX -->|对象读写| S3[S3 兼容对象存储]
    CX -->|检索投影| ES[Elasticsearch]
    CX -->|指标与 Trace| OBS[Prometheus / Grafana / Tempo]
```

系统对外只有两类入口：

- 控制面 REST：注册登录、Workspace、成员、文档元数据、评论、文件、预约和搜索。
- 实时面 WebSocket：加入文档、Yjs update、presence、ACK、重连和会话控制。

## 4. 演进中的逻辑架构

### 4.1 R0.1–R0.2：先完成可靠纵切

```mermaid
flowchart LR
    WEB[Browser\nReact + Tiptap + Yjs]
    CORE[core-service\nJava 模块化单体]
    COLLAB[collaboration-service\nJava + Netty\n连接层与协作层同进程]
    CODEC[collab-codec-service\nTypeScript + Yjs]
    DB[(PostgreSQL)]
    REDIS[(Redis\nR0.1 Identity 限流\nR0.2 ticket/临时状态)]

    WEB -->|REST| CORE
    WEB <-->|WebSocket| COLLAB
    CORE --> DB
    CORE --> REDIS
    COLLAB --> DB
    COLLAB --> REDIS
    COLLAB -.异步快照任务.-> CODEC
```

`core-service` 内部至少按以下模块分包，并禁止跨模块直接访问内部 repository：

```text
identity
workspace
document-metadata
authorization
shared-observability
```

这不是“一个 package 放所有代码”的大单体，而是带依赖规则和独立测试的模块化单体。R0.2 以前不引入 API Gateway、RocketMQ、Elasticsearch、XXL-JOB 或 Kubernetes。

### 4.2 R0.3–R1.0：目标逻辑架构

```mermaid
flowchart LR
    B[Browser\nReact + Tiptap + Yjs]
    N[Nginx / Ingress]
    AG[API Gateway\nJava]
    RG[Realtime Gateway\nJava + Netty]
    CORE[Core / 已提取的控制面服务\nJava]
    CN[Collaboration Node\nJava\nSingle Writer]
    CW[Codec Service\nTypeScript + Yjs]
    DB[(PostgreSQL 18.6\n按服务 schema)]
    R[(Redis / Valkey)]
    MQ[(RocketMQ)]
    SEARCH[Search Service\nJava]
    ES[(Elasticsearch)]
    FILE[File Service\nJava]
    S3[(S3 API)]
    RES[Reservation Service\nJava]
    OBS[Prometheus / Grafana / Tempo]

    B --> N
    N --> AG
    N --> RG
    AG --> CORE
    AG --> SEARCH
    AG --> FILE
    AG --> RES
    RG <-->|gRPC 双向流| CN
    CN --> DB
    CN --> R
    CN -.异步 compact / materialize.-> CW
    CN --> MQ
    CORE --> DB
    MQ --> SEARCH
    SEARCH --> ES
    FILE --> S3
    FILE --> DB
    RES --> R
    RES --> DB
    RES --> MQ
    OBS -.采集.-> AG
    OBS -.采集.-> RG
    OBS -.采集.-> CN
```

目标图是边界地图，不是起步清单。最终是否提取 `identity-service`、`workspace-service` 和 `document-service`，取决于演进文档中的拆分门槛。

## 5. 运行时组件及所有权

| 组件 | 语言 | 核心职责 | 明确不负责 |
|---|---|---|---|
| Web | TypeScript | 编辑器、Yjs 本地事务、pending update、UI | 耐久 ACK、owner 选择 |
| API Gateway | Java | REST 路由、统一外部策略、粗粒度限流 | WebSocket 数据面、业务事务 |
| core-service | Java | 初期身份、Workspace、文档元数据和权限 | Yjs 语义、operation log |
| Realtime Gateway | Java | WS 生命周期、ticket、协议解析、本地 fan-out、背压 | 分配 `serverSeq`、文档事实写入 |
| Collaboration Service | Java | owner、去重、排序、持久化、ACK、恢复、权限复核；每个实例称 collaboration node | CRDT 算法实现、搜索查询 |
| Codec Service | TypeScript | Yjs 二进制合并、GC、物化、校验、diff | 会话、权限、路由、事实写入 |
| Search Service | Java | 消费投影事件、索引、权限过滤后的查询 | 文档事实写入 |
| File Service | Java | 上传会话、元数据、S3 适配、配额 | 代理传输大文件字节 |
| Reservation Service | Java | 库存、hold、确认、补偿、对账 | 协作文档处理 |
| PostgreSQL | — | 事务事实、fencing、Outbox | presence 高频状态 |
| Redis | — | 缓存、WS ticket、粗 presence、预约原子预扣 | owner 正确性根基 |
| RocketMQ | — | 可靠异步事件 | 实时 update 广播 |
| Elasticsearch | — | 可重建全文检索投影 | 权威文档内容 |

## 6. 部署架构

### 6.1 本地开发部署

16 GB 开发机按 profile 启动，不常驻全套组件：

```text
phase1         PostgreSQL + Redis + Nacos + core-service
core           PostgreSQL + Redis + Nacos                    # R0.0 起的基础设施组
collaboration  core + core-service + collaboration-service + codec
async          core + RocketMQ + Elasticsearch + search-service
file           core + S3-compatible storage + file-service
observe        app + Prometheus + Grafana + Tempo
full           只在集成验收时短时运行
```

Phase 1 使用 PostgreSQL、Redis 与 core-service；Redis 首先只承载注册/登录限流。Nacos 可以同时运行做注册验证，但控制面业务正确性不依赖它。

### 6.2 R0.3 双节点部署

```mermaid
flowchart TB
    subgraph CLIENTS[客户端]
        C1[Browser A]
        C2[Browser B]
    end

    LB[Nginx]

    subgraph GW[Realtime Gateway 集群]
        G1[gateway-1]
        G2[gateway-2]
    end

    subgraph CN[Collaboration Node 集群]
        N1[node-1]
        N2[node-2]
    end

    NACOS[(Nacos\n发现，不保存 owner 真相)]
    PG[(PostgreSQL\nlease + epoch + op log)]
    REDIS[(Redis)]
    CODEC1[codec-1]
    CODEC2[codec-2]

    C1 --> LB
    C2 --> LB
    LB --> G1
    LB --> G2
    G1 <-->|gRPC stream| N1
    G1 <-->|gRPC stream| N2
    G2 <-->|gRPC stream| N1
    G2 <-->|gRPC stream| N2
    G1 -.发现.-> NACOS
    G2 -.发现.-> NACOS
    N1 -.注册.-> NACOS
    N2 -.注册.-> NACOS
    CODEC1 -.注册.-> NACOS
    CODEC2 -.注册.-> NACOS
    N1 --> PG
    N2 --> PG
    N1 --> REDIS
    N2 --> REDIS
    N1 -.异步调用.-> CODEC1
    N2 -.异步调用.-> CODEC2
```

生产式部署原则：

- Gateway 尽量无状态；连接状态只存在本机，客户端可重连。
- Collaboration Node 持有文档会话内存，但状态可由数据库恢复。
- Codec 无状态，可按 CPU 与任务积压扩容。
- PostgreSQL 是 owner fencing 和耐久日志的最终仲裁者。
- 建立的 gateway ↔ collaboration 流不因 Nacos 短时不可用而主动中断。

## 7. 服务发现与 Nacos 边界

### 7.1 使用方式

- Java 服务通过 Spring Cloud Alibaba 注册、订阅。
- TypeScript codec 使用受锁定版本的 Nacos Node SDK 直接注册临时实例。
- codec 元数据至少包含 `language=typescript`、`protocol=http|grpc`、`codec=yjs`、`schemaVersion`。
- 第一版也允许 Java 使用 Compose DNS + 固定逻辑地址；接口稳定后再接 Nacos。
- Nacos 配置中心可以分发非敏感动态配置；密钥不写入 Nacos 明文配置或 Git。

### 7.2 Nacos 不承担的职责

- 不保存 `documentId → owner` 的强一致映射。
- 不提供 fencing token。
- 不判断 lease 是否仍有效。
- 不替代 PostgreSQL 事务、Redis、RocketMQ 或服务调用协议。

Gateway 使用 rendezvous hashing 选择**候选节点**，候选节点必须通过 PostgreSQL CAS 获取 lease 并取得递增 epoch。缓存命中旧 owner 时，节点返回 `NOT_OWNER(currentEpoch?)`，Gateway 刷新路由。

### 7.3 Nacos 故障时的行为

| 故障 | 允许的降级 |
|---|---|
| Nacos 短时不可用 | 使用本地缓存实例；已建立流继续工作 |
| 新实例无法注册 | 不接入流量，健康检查报错 |
| 服务列表陈旧 | 调用失败后有限重试其他缓存实例；禁止无限重试 |
| codec 无可用实例 | 实时编辑继续；snapshot/materialize 任务积压 |
| 无法确认 owner | 查询 PostgreSQL stream head；不能由 Nacos 猜测 |

## 8. 同步链路

### 8.1 控制面 REST

```mermaid
sequenceDiagram
    participant B as Browser
    participant G as API Gateway
    participant C as Core/Domain Service
    participant D as PostgreSQL

    B->>G: HTTPS + Access Token
    G->>C: 转发请求与 trace context
    C->>C: 本地 JWT 校验 + 租户/权限判断
    C->>D: 单服务事务
    D-->>C: commit
    C-->>G: DTO / Problem response
    G-->>B: HTTP response
```

同步调用规则：

- 每个资源服务本地校验 JWT 和细粒度权限，不能只信任 Gateway。
- 任何跨服务调用都要有连接、响应、总体超时以及调用指标。
- 重试只用于幂等请求和明确的瞬时错误；写请求不可盲目重试。
- 业务事务内不等待不可控远程服务，跨聚合结果用 Outbox 事件衔接。

### 8.2 WebSocket 加入与更新

```mermaid
sequenceDiagram
    participant B as Browser/Yjs
    participant G as Realtime Gateway
    participant O as Collaboration Owner
    participant D as PostgreSQL
    participant PG as Peer Gateways

    B->>G: WSS ticket + JOIN(documentId,lastSeenServerSeq)
    G->>O: JOIN route
    O->>D: 验权、读取 snapshot/log 与 high watermark
    O-->>G: snapshot + replay + H
    G-->>B: CATCH_UP
    B-->>G: SYNCED(H)
    G-->>O: connection LIVE

    B->>B: Yjs local transaction + IndexedDB pending
    B->>G: UPDATE(clientInstanceId,clientSeq,bytes)
    G->>O: route(documentId,ownerEpoch)
    O->>O: auth/rate/size/dedupe
    O->>D: epoch 条件写 + op batch
    D-->>O: commit(serverSeq)
    O-->>G: ACK(serverSeq)
    O-->>PG: 每个订阅 Gateway 一份广播
    G-->>B: ACK / UPDATE
    B->>B: ACK 后移除 pending update
```

热路径中不允许：

- 调用 codec 做常规 merge/materialize；
- 发布 MQ 后才 ACK；
- 在 Netty EventLoop 上执行 JDBC、阻塞 RPC 或压缩；
- 为每个远端浏览器建立一次 owner 内部 RPC；
- 把 presence 持久化为 operation。

### 8.3 Codec 调用链路

codec 默认只在快照、投影和修复任务中异步调用：

```mermaid
sequenceDiagram
    participant J as Java Snapshot Job
    participant D as Collaboration DB
    participant C as TS Codec
    participant Q as Outbox

    J->>D: 读取 VALID snapshot + (baseSeq,targetSeq] ops
    J->>C: compact(binary payload, schemaVersion)
    C-->>J: snapshot/stateVector/projection/checksum
    J->>J: 独立加载或二次校验结果
    J->>D: 写 VERIFYING snapshot
    J->>D: CAS current snapshot → VALID
    J->>Q: 同事务写 ProjectionUpdated
```

大 payload 优先使用 gRPC binary 或 S3 object key，不长期采用 JSON Base64。codec 同步进入更新热路径只能通过单独 ADR 决定，并必须先回答内容级验证收益是否值得延迟、可用性和容量成本。

## 9. 异步链路

```mermaid
flowchart LR
    TX[Java 业务事务] -->|同事务| FACT[(事实表)]
    TX -->|同事务| OUT[(outbox_event)]
    OUT --> RELAY[Java Outbox Relay]
    RELAY --> MQ[(RocketMQ)]
    MQ --> SEARCH[Search Consumer\nJava]
    MQ --> AUDIT[Audit Consumer\nJava]
    MQ --> NOTIFY[Notification Consumer\nJava]
    MQ --> ANALYTICS[Analytics Consumer\nJava]
    SEARCH --> ES[(Elasticsearch)]
```

事件信封至少包含：

```json
{
  "eventId": "uuid",
  "eventType": "DocumentProjectionUpdated",
  "schemaVersion": 1,
  "aggregateType": "DOCUMENT",
  "aggregateId": "10086",
  "aggregateVersion": 1234,
  "workspaceId": "20001",
  "occurredAt": "2026-09-16T08:00:00Z",
  "traceId": "trace-id",
  "data": {}
}
```

异步不变量：

- Relay 至少一次投递，消费者必须以 `(consumerGroup,eventId)` 幂等。
- 同一聚合需要顺序时以 `aggregateId` 作为 message group；不宣称全局有序。
- 投影消费者比较 `aggregateVersion`，旧事件不覆盖新状态。
- 重试有上限，最终进入 DLQ；DLQ 必须有查询、重放和修复 runbook。
- 搜索、通知、审计停机不会阻断实时编辑和控制面事实提交。

## 10. 数据所有权

### 10.1 初期逻辑所有权

即使部署在同一个 PostgreSQL 实例，表也按领域逻辑归属：

| 逻辑 owner | 表/数据 |
|---|---|
| identity module | `user`、`user_credential`、`refresh_session` |
| workspace module | `workspace`、`workspace_member`、`workspace_invitation` |
| document module | `document`、`document_permission`、评论与命名版本 |
| collaboration module | `document_stream_head`、`document_operation_batch`、`document_snapshot`、`document_projection` |
| file module | `file_object`、`file_blob`、`multipart_upload`、`multipart_part`、`file_reference` |
| reservation module | `reservation_*` |
| 各事务服务 | 自己的 `outbox_event` |

### 10.2 数据访问规则

- 一个模块/服务只能写自己拥有的表。
- 初期模块之间通过应用接口调用，不直接拿对方 mapper。
- 提取为服务后，禁止跨 schema join 和数据库外键；仅保存稳定 ID。
- 列表和聚合页面通过 API composition 或专用读模型构造。
- ES、Redis、`document_projection` 都不能反向成为权威事实源。
- Flyway migration 与数据 owner 同仓、同服务版本发布。

## 11. 故障隔离与降级矩阵

| 故障 | 用户影响 | 系统行为 | 恢复依据 |
|---|---|---|---|
| codec 全部不可用 | 搜索/快照延迟 | 实时更新照常落库；任务排队、告警 | op log 重做 |
| RocketMQ 不可用 | 异步功能延迟 | 事实 + outbox 正常提交；Relay 重试 | outbox |
| Elasticsearch 不可用 | 搜索不可用或陈旧 | 返回明确降级，不回退扫描主库 | 全量 reindex |
| Redis 不可用 | ticket/缓存/预约受影响 | 协作 owner 正确性不依赖 Redis；按功能 fail closed/open | PostgreSQL 事实 |
| Nacos 不可用 | 新连接/扩容可能受限 | 缓存发现信息、保留已建流 | Nacos 恢复 + 重注册 |
| Collaboration Owner 崩溃 | 文档短暂重连 | 新节点 CAS 获取新 epoch，snapshot + log 恢复 | PostgreSQL |
| 旧 Owner 复活 | 不应造成双写 | DB 拒绝 stale epoch，节点自我降级 | fencing |
| Gateway 崩溃 | 本机连接断开 | 客户端携 pending 与 lastSeenSeq 重连 | IndexedDB + op log |
| PostgreSQL 不可用 | 不能安全写 | 不发送 ACK；停止接收新写，保留客户端 pending | 客户端重试 |
| 慢客户端 | 该连接重同步 | presence 覆盖；update 达阈值后断开并要求 snapshot | snapshot |
| 坏 operation / snapshot | 单文档隔离 | 标记 `QUARANTINED`，禁止静默跳过 | 原始 bytes + 前一快照 |

## 12. 安全边界

- Access token 短期有效，使用非对称签名、`kid` 和 JWKS；各资源服务本地校验。
- Refresh token 只保存 hash，采用 family、轮换和 reuse detection。
- Redis 不参与正常 JWT 验签，不保存 refresh-session 事实；Identity 阶段只承担带 TTL 的注册/登录限流。
- WebSocket 通过 30 秒、一次性 ticket 升级，不把长期 JWT 放 query string。
- 检查 `Origin`、子协议、帧大小、解压后大小、频率和租户配额。
- 所有数据访问显式带 `workspaceId`，并用跨租户越权测试验证。
- 权限事件用于快速撤权，短 TTL / 周期复核用于事件丢失兜底。
- 日志不输出 update bytes、密码、JWT、refresh token 或预签名 URL。
- Java 无法理解 opaque Yjs update 的内容语义；内容 schema 验证由 codec materialize 完成，不能在文档中假称 Java 已逐更新完成内容审核。

## 13. 可观测性边界

贯穿 REST、WebSocket、gRPC、codec 和 MQ 的关联字段：

```text
traceId
requestId / connectionId
documentId（采样、脱敏）
operationId
clientInstanceId + clientSeq
serverSeq
ownerNodeId + ownerEpoch
eventId + aggregateVersion
```

最低必备仪表：

- Gateway：连接数、握手结果、入/出字节、outbound queue bytes、慢连接断开、presence drop。
- Collaboration：活跃 session/owner、更新接收/去重、持久化与广播延迟、恢复时间、lease 续期失败、stale epoch 拒绝。
- Async：outbox age、MQ lag/retry/DLQ、projection lag、codec job backlog。
- JVM：heap、GC pause、线程、Netty direct memory、EventLoop task latency。

指标中的 P95/P99 使用 histogram 汇总，不在单实例先算 percentile 再相加。

## 14. 架构验收场景

每次改变服务边界后，至少重新运行：

1. 已提交但 ACK 丢失，客户端重发后返回原 `serverSeq`。
2. Gateway 在更新中途被 kill，客户端重连不丢 pending update。
3. Owner 在提交前和提交后分别被 kill，新 owner 恢复结果正确。
4. 旧 owner 经长 GC pause 后恢复，其旧 epoch 写入被拒绝。
5. codec 停机 30 分钟，编辑正常，恢复后 snapshot backlog 清空。
6. RocketMQ/ES 停机，事实写入不受影响，恢复后投影追平。
7. Viewer 发送伪造 update 被拒绝；Editor 权限撤销后现有连接失去写权限。
8. 慢客户端超过 byte budget 后被断开，其余用户 P99 不明显恶化。
9. 两个 codec 实例注册 Nacos，Java 调用能负载均衡；摘除后不再接收新调用。
10. 从全空环境按 Compose profile 启动，Flyway 与契约检查可重复执行。

## 15. 明确禁止的“伪架构”

- 为展示微服务而第一天拆 identity/workspace/document/task/comment 等十个服务。
- 所有服务共享一个数据库用户并随意跨表查询。
- 用 Nacos、一致性哈希或 Redisson 锁单独宣称实现了 Single Writer。
- 把 RocketMQ 放进每次按键的实时热路径。
- 用 Redis Pub/Sub 代替耐久 operation log。
- Java 包裹 TypeScript codec，只做一次无价值的网络转发。
- Search Service 直接读取 Yjs binary，或 codec 被所有业务服务随意调用。
- 在 Gateway 中执行业务事务和 Yjs materialize。
- 在未测量前做 Block 分片、ShardingSphere、Kubernetes、多地域多活。

## 16. 决策检查清单

准备新增组件或拆服务前，必须回答：

- 它解决了哪个已测量的问题？
- 为什么模块内隔离不能解决？
- 新的事实源和数据 owner 是谁？
- 同步调用失败时，用户看到什么？
- 是否能从事实源重建投影？
- 超时、重试、幂等、背压和 DLQ 分别在哪里？
- 如何灰度、验证、回滚？
- 新边界是否仍保持 Java 掌握业务与基础设施主控？
- 这项复杂度是否有自动化测试、指标和故障演练证明？

具体拆分顺序、迁移与回滚步骤见 [微服务渐进式演进计划](02-microservice-evolution.md)。
