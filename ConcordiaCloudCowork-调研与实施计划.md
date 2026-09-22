# ConcordiaCloudCowork：分布式实时协作平台调研与实施计划

> 文档状态：背景调研 v1.0；具体执行基线见 `docs/`  
> 调研日期：2026-09-16  
> 适用对象：以 Java 后端求职、系统设计与工程实践为主要目标的个人项目  
> 目标版本：先完成可演示、可恢复、可压测的实时协作主线，再扩展搜索、文件、预约与 AI

> 已拆分的执行文档入口：[docs/README.md](docs/README.md)  
> 阶段编号、接口和数据迁移若与本文旧章节不一致，以 `docs/01-roadmap.md` 及对应专项文档为准。

---

## 0. 先读这一页：最终建议

这个项目值得做，但必须把范围和技术边界收紧。推荐的产品定位仍然是：

> **ConcordiaCloudCowork —— 面向团队的分布式实时协作 Workspace。**

真正的项目主线只有一条：

> **多人编辑产生 Yjs 二进制更新，Java 实时系统负责连接、鉴权、文档归属、可靠持久化、重连回放、广播、背压、故障转移与可观测性。**

其余功能都是围绕这条主线逐步增加的业务侧证据，而不是平行开发的十几个“小系统”。

### 0.1 必须保留的设计

- Tiptap/ProseMirror + Yjs 作为前端编辑与 CRDT 基础。
- Java 21、Spring Boot/Spring Cloud Alibaba、Netty、PostgreSQL、Redis、RocketMQ 作为主要后端栈。
- 文档级单写者（Single Writer）作为顺序、归属和资源管理模型。
- Snapshot + Operation Log 作为恢复模型。
- WebSocket 连接层最终与协作计算层分离。
- RocketMQ 只走异步事件链路，不进入实时编辑热路径。
- 搜索、文件、资源预约、可观测性作为后续有明确价值的扩展模块。

### 0.2 必须修正的四点

1. **Yjs 更新不是手写的 `INSERT(position, content)` OT 操作。** 持久化对象应是 Yjs 产生的二进制 update，加上 `documentId/clientInstanceId/clientSeq/serverSeq/epoch` 等工程元数据。
2. **Yjs 本身不要求服务端全局排序才能收敛。** Yjs update 具备交换、结合、幂等性质；单写者的价值是稳定版本号、去重、鉴权、广播顺序、日志水位和故障恢复，而不是替 Yjs 做冲突合并。
3. **Block-based 不等于立即按 Block 分片。** v1 保持“一篇文档一个 Y.Doc”，给顶层 block 设置稳定 ID；Block 级路由和 Yjs subdocument 只在真实指标证明有必要后实验。
4. **MinIO 不再作为默认实现。** MinIO 社区仓库已于 2026-04-25 归档，社区版也已转为源码分发。应用应只依赖 S3 接口；本地默认可用 RustFS，MinIO 仅作为历史兼容实验。

### 0.3 推荐的交付顺序

```text
R0.1 两浏览器实时协作
  ↓
R0.2 持久化、断线重连、快照与崩溃恢复
  ↓
R0.3 网关/协作节点拆分、双节点归属与故障转移
  ↓
R0.4 可靠事件、搜索与文件
  ↓
R0.5 资源预约、监控、压测与故障演练
  ↓
R1.0 面试材料、部署脚本、演示视频与真实性能报告
```

在 R0.2 以前，不接 Elasticsearch、RocketMQ、XXL-JOB、SkyWalking、Kubernetes、ShardingSphere 或 AI。

---

## 1. 项目成功的定义

本项目不是以“服务数量”或“组件数量”为成功标准。R1.0 必须同时满足以下四类条件。

### 1.1 产品闭环

用户能够：

1. 注册、登录并创建 Workspace。
2. 邀请成员并授予 Owner/Admin/Editor/Viewer 权限。
3. 创建富文本文档，两名以上用户同时编辑并看到光标/选区。
4. 断网编辑后重新连接，内容最终收敛且不重复、不丢失。
5. 对文本范围添加评论，后续文字变化后评论锚点仍尽量稳定。
6. 查看命名版本并从版本创建副本。
7. 搜索文档，上传附件，并收到相关通知。
8. 在预约中心抢占有限资源，系统不超卖且可恢复失败请求。

### 1.2 分布式闭环

- 两个实时网关实例可以同时承载连接。
- 同一文档在同一时刻只有一个有效 owner epoch。
- owner 崩溃后，新节点能从 snapshot + operation log 恢复。
- 旧 owner 的写入会被 fencing token 拒绝，不能形成双写。
- 客户端在“已落库但 ACK 丢失”时重发，不会重复生效。
- 慢客户端不会拖垮整篇热点文档。
- 权限撤销后，已有 WebSocket 会话能够被终止或降权。

### 1.3 工程闭环

每个核心模块都必须至少留下：

- 一篇 ADR（为什么这样选）。
- 自动化测试。
- 可观察指标和日志。
- 一次失败演练。
- 一份压测或基准数据。
- 一条“发现问题 → 定位 → 修改 → 前后对比”的优化记录。

### 1.4 面试闭环

任何写进简历的数字都能由仓库中的脚本和报告复现。不得把“设计目标”写成“实测结果”。

---

## 2. 调研结论与技术可行性

### 2.1 Yjs 与 Java 的真实边界

[Yjs 官方文档](https://docs.yjs.dev/api/document-updates)说明，document update 是压缩后的二进制数据，并具有交换、结合和幂等性质；它还支持基于 state vector 计算差异，以及在不加载完整 `Y.Doc` 的情况下合并 update。但官方同时指出：这种二进制合并不会垃圾回收已删除内容，最终仍需加载 `Y.Doc` 做压缩清理。

截至调研日，Yjs/Yrs 主流官方生态包括 JavaScript、Rust、Python、Ruby、.NET、Swift 等，[y-crdt 项目的能力表](https://github.com/y-crdt/y-crdt)没有成熟 JVM 绑定；其 JVM binding 招募事项仍可在项目 issue 中看到。结论是：

- 不应自行实现 Yjs 算法或 binary codec。
- 不应把未成熟 Java port 作为项目根基。
- 不应通过 JNI 强行接入 Yrs 作为第一版方案；它会引入跨平台构建、native memory、崩溃定位和 CI 复杂度。
- 可以让 Java 把 Yjs update 当作 opaque binary，承担绝大多数分布式工程职责。
- 合并、GC、state vector、文档 materialize 和 schema 检查由一个很窄的 **codec-worker** 完成。第一版使用官方 Yjs/TypeScript；后续可比较 Rust/Yrs sidecar。

这不是逃避核心，而是准确划分边界：CRDT 算法使用成熟实现，Java 负责更适合面试展示的实时分布式基础设施。

### 2.2 推荐的 Yjs 集成路线

| 方案 | 开发速度 | Java 工程含量 | 风险 | 结论 |
|---|---:|---:|---:|---|
| Tiptap + Hocuspocus 全套 | 高 | 低 | Java 退化为业务 API | 仅用于对照 PoC |
| Java 实现 y-protocol/Yjs | 低 | 表面高 | 正确性与维护风险极高 | 不做 |
| Java + Yrs JNI | 中低 | 中 | native 构建/内存/崩溃复杂 | 后期实验 |
| **Java opaque update + TS codec-worker** | **中高** | **高** | 无法在 Java 内解释更新语义 | **推荐** |

推荐模式下：

- 浏览器使用 Yjs 生成和应用 update。
- Java 给 update 分配稳定 `serverSeq`、做去重、授权、持久化和广播。
- codec-worker 只提供 `merge/compact/materialize/validate` 等窄接口，不持有用户会话，也不决定路由和持久化成功。
- 若未来要求“每次更新同步做服务端 schema 验证”，需要把 codec 放入热路径；这是 R0.2 的明确决策门，而不是现在暗中假设已经解决。

### 2.3 Single Writer 的正确含义

单写者不等于“CRDT 只能单点合并”。它解决的是：

- 生成连续的 `serverSeq` 和明确的 durable watermark。
- 对 `(clientInstanceId, clientSeq)` 去重。
- 对同一文档串行执行权限、配额和状态变更。
- 每个网关只接收一份跨节点广播，再本地 fan-out。
- 把 owner 生命周期、内存占用和故障恢复变得可推理。

不能只靠一致性哈希宣称 Single Writer。节点列表变化、网络分区和旧节点暂停恢复时都可能双写。最终方案必须增加：

- owner lease；
- 单调递增的 owner epoch/fencing token；
- 数据库写入时校验 epoch；
- 旧 owner 被拒绝后的自我降级与会话迁移。

### 2.4 文档模型结论

v1 使用：

```text
Document metadata（PostgreSQL）
  └── 一个 Y.Doc（内容事实源）
       └── ProseMirror/Tiptap tree
            ├── paragraph[blockId]
            ├── heading[blockId]
            ├── codeBlock[blockId]
            └── taskItem[blockId]
```

不在 v1 同时维护一份权威 `document_block.content`。否则 PostgreSQL block、Yjs 状态和 Elasticsearch 文档会形成三个事实源。

Block 的价值先用于：

- 评论、任务与附件引用；
- 搜索结果定位；
- AI 后续按块读取；
- 局部订阅与热点分析的埋点。

[Yjs subdocuments](https://docs.yjs.dev/api/subdocuments)支持懒加载，但 provider 必须额外负责同步，且并非所有 provider 都完整支持。只有当单文档体积、首屏加载或广播指标超限时，才进入 Block/subdocument 分片实验。

### 2.5 评论锚点结论

评论不能只存字符起止下标。普通下标会被远端插入/删除破坏。应使用 [Y.RelativePosition](https://docs.yjs.dev/api/relative-positions) 编码评论起止位置，并同时存：

- `anchor_start` / `anchor_end` 二进制；
- 创建时选中文本 `quoted_text`；
- `block_id`；
- 无法还原时的降级状态 `ORPHANED`。

### 2.6 Snapshot + Operation Log 结论

[Figma 的公开实践](https://www.figma.com/blog/making-multiplayer-more-reliable/)说明了只依赖周期 checkpoint 会形成数据丢失窗口和部署时 checkpoint 峰值，后来通过 WAL 提升可靠性。ConcordiaCloudCowork 采用同样的工程原则，但不复制其内部实现：

- operation log 是增量耐久事实；
- snapshot 是恢复加速器；
- snapshot 失败不能影响 operation 接收；
- snapshot 生成使用 high watermark，不需要长时间锁住文档；
- 删除旧日志前，必须验证新 snapshot 可独立恢复并保留至少两个已验证快照。

### 2.7 RocketMQ 的边界

RocketMQ 不承担编辑 update 的实时广播。热路径是：

```text
Browser → WebSocket → owner → durable append → WebSocket fan-out
```

RocketMQ 承担：

```text
DocumentChanged → Search / Audit / Notification / Analytics / AI
FileUploaded    → VirusScan / Parse / Preview
Reservation    → Persistence / Expiry / Notification
```

[RocketMQ 5 FIFO 文档](https://rocketmq.apache.org/docs/featureBehavior/03fifomessage/)明确指出顺序只在 message group 内成立，而且生产端也要单生产者、串行发送；因此需要按 `aggregateId` 做 message group，而不是宣称全局有序。[事务消息](https://rocketmq.apache.org/docs/featureBehavior/04transactionmessage/)只保证生产端本地事务与消息发送的最终一致，下游仍然必须幂等。

### 2.8 当前组件版本与维护性结论

- [Spring Cloud Alibaba 2025.x 版本矩阵](https://sca.aliyun.com/en/docs/2025.x/overview/version-explain/)中，2025.1.x 对应 Spring Boot 4.0.x / Spring Cloud 2025.1.x；Spring 官方兼容表已将 Cloud 2025.0.x 标为 EOL。绿地项目因此以 **Boot 4.0.x + Cloud 2025.1.x + SCA 2025.1.x** 为候选线，不跨兼容矩阵自由拼版本；精确三元组在 Phase 0 通过 BOM、最小启动、Nacos 注册和 Testcontainers 测试后锁定。
- Java 21 仍作为项目基线，不追求用最新 JDK 展示新奇 API。
- [PostgreSQL 版本策略](https://www.postgresql.org/support/versioning/)显示主版本 18 支持到 2030 年；项目以当前修复版 **PostgreSQL 18.6** 为开发基线，后续跟随 18.x 安全与缺陷修复升级。
- Redis 8 提供 RSALv2/SSPLv1/AGPLv3 三种许可选择；个人开源项目可使用，但 README 中应注明版本与许可。对许可敏感时可提供 Valkey 兼容 profile。
- Elasticsearch 使用官方 Java API Client；客户端与服务端 major/minor 应一起锁定，避免只写 `latest`。
- [MinIO 社区仓库](https://github.com/minio/minio)已经归档。应用只面向 S3 API，开发环境默认选 Apache-2.0 的 RustFS，并把具体存储实现隐藏在 adapter 后面。

### 2.9 技术可行性地图

这里的“准生产级”是指：有明确不变量、自动测试、监控、失败恢复和运行手册；个人项目没有真实线上流量与运维团队，不能把它宣传为已经达到商业生产级。

| 能力 | 实现归属 | R1.0 深度 | 说明 |
|---|---|---|---|
| CRDT 合并算法 | 成熟组件 Yjs | 集成到准生产级 | 不自研算法 |
| 富文本编辑器 | Tiptap/ProseMirror | 产品可演示 | 只做常用节点 |
| Yjs custom provider | 自己实现 | 准生产级 | 重连、ACK、去重、离线是核心 |
| WebSocket/Netty gateway | 自己实现 | 准生产级 | 连接、心跳、限流、背压、fan-out |
| 文档 owner/路由 | 自己实现 | 准生产级 | lease、epoch、fencing、failover |
| operation log/snapshot | 自己实现 | 准生产级 | checksum、回放、校验、清理 |
| codec-worker | 官方 Yjs + 薄封装 | 准生产级 | merge/GC/materialize/validate |
| Presence | 自己实现协议层 | 准生产级 | 临时状态、可丢弃、限频 |
| 身份/Workspace/权限 | Spring Security + 自己实现领域 | 准生产级 | RBAC、租户隔离、撤权 |
| 缓存/WS ticket | Redis + 自己实现策略 | 准生产级 | 不把 Redis 锁当 fencing |
| 可靠领域事件 | RocketMQ + Outbox | 准生产级 | 重试、幂等、DLQ、积压恢复 |
| 全文搜索 | Elasticsearch | 准生产级投影 | 可重建、版本防乱序 |
| 大文件/分片上传 | S3 API + provider | 准生产级 | 预签名、断点续传、清理 |
| 高并发预约 | 自己实现领域与一致性 | 准生产级 | Lua、MQ、补偿、对账 |
| XXL-JOB | 成熟组件 | 有代表性任务 | 不重复造调度平台 |
| JVM/GC/Direct Memory | 实验与报告 | 原理验证 + 实测 | G1/ZGC 不预设结论 |
| ShardingSphere | 成熟组件 | 可选原理验证 | 没有数据压力不进入主线 |
| Kubernetes | 成熟平台 | 可选单机实验 | 不宣称生产集群经验 |
| RAG/Agent | 成熟框架 + 自己集成 | R1.0 后原理验证 | 不阻塞传统后端主线 |
| Block 动态分片 | 自研研究项 | 暂不做 | 先用指标证明必要性 |
| 自研 CRDT/跨地域多活 | 自研高风险 | 不做 | 超出求职项目收益边界 |
| 表格公式/白板引擎 | 产品大模块 | 不做 | 会稀释实时后端主线 |

---

## 3. 范围控制

### 3.1 R0.2 MVP 必做

- 用户注册、登录、刷新令牌、登出。
- Workspace 创建、邀请、成员列表、角色变更。
- 文档元数据创建、列表、归档。
- Tiptap 基础富文本：标题、段落、列表、代码块。
- 两浏览器实时协作、presence、光标/选区。
- 本地离线缓存与重连补交。
- operation 去重、持久化、ACK、重放。
- snapshot 生成与崩溃恢复。
- Viewer 只读、Editor 可写、权限撤销生效。
- 基础指标、结构化日志、自动化测试。

### 3.2 R1.0 必做

- realtime gateway 与 collaboration node 分离。
- 两个 collaboration node 的 owner lease、epoch、failover。
- RocketMQ 可靠事件和幂等消费。
- 文档全文检索。
- S3 兼容文件上传、分片上传、秒传策略。
- 评论、任务、通知。
- 高并发资源预约。
- Prometheus + Grafana + tracing。
- 可复现的性能与故障报告。
- Docker Compose 一键启动的分层 profiles。

### 3.3 R1.0 明确不做

- 自研完整 CRDT/OT。
- 跨地域多活和强一致全球路由。
- 自动 Block 级动态分片。
- 在线表格公式引擎。
- 白板图形引擎。
- 视频转码平台。
- 自建向量数据库。
- 生产级 Kubernetes 多集群。
- 为展示而加入 Seata、ShardingSphere 或全链路压测平台。

这些可以成为独立实验，但不能阻塞主线。

---

## 4. 架构蓝图

### 4.1 最终逻辑架构

```mermaid
flowchart LR
    B[Browser\nReact + Tiptap + Yjs]
    N[Nginx / Ingress]
    AG[API Gateway\nSpring Cloud Gateway]
    RG[Realtime Gateway\nJava + Netty]
    IAM[Identity Service]
    WS[Workspace Service]
    DS[Document Service]
    CN[Collaboration Node\nSingle Writer per Document]
    CW[Codec Worker\nYjs merge/materialize]
    DB[(PostgreSQL 18.6)]
    R[(Redis)]
    MQ[(RocketMQ)]
    ES[(Elasticsearch)]
    S3[(S3-compatible Storage)]
    OBS[Prometheus / Grafana / Tracing]

    B --> N
    N --> AG
    N --> RG
    AG --> IAM
    AG --> WS
    AG --> DS
    RG <-->|gRPC bidi stream| CN
    CN --> DB
    CN --> R
    CN --> CW
    CN --> MQ
    DS --> DB
    MQ --> ES
    MQ --> S3
    IAM --> DB
    WS --> DB
    OBS -.scrape/trace.-> AG
    OBS -.scrape/trace.-> RG
    OBS -.scrape/trace.-> CN
```

### 4.2 实际演进，不从最终图开工

#### 阶段 A：最小纵切

```text
web
core-service（身份、Workspace、文档元数据）
collab-node（Netty WebSocket + 单写者暂时同进程）
codec-worker
PostgreSQL
```

#### 阶段 B：可靠协作

增加 Redis；完成 op log、snapshot、离线重放、权限撤销。仍不加 MQ/ES。

#### 阶段 C：分布式协作

从 collab-node 中拆出 realtime-gateway；增加 gRPC 双向流、两个协作节点、owner lease 和 fencing。

#### 阶段 D：业务微服务

按明确的调用和数据边界拆出 identity/workspace/document/search/file/reservation，而不是按数据库表拆服务。

### 4.3 为什么控制面与实时数据面要分开

- 控制面：低到中 QPS、事务和权限规则更复杂，使用 Spring MVC/MyBatis。
- 实时面：长连接、ByteBuf、EventLoop、背压和热点文档，使用 Netty。
- 两者共享“权限契约”和事件格式，不共享 DAO 或数据库表。
- Spring Cloud Gateway 负责 REST；专用 Netty gateway 负责 WebSocket，避免一个网关同时背负完全不同的资源模型。

---

## 5. 实时协作协议设计

### 5.1 客户端身份

必须区分：

- `userId`：登录用户。
- `deviceId`：一个浏览器设备，持久保存。
- `clientInstanceId`：一次编辑器实例启动生成的 UUID。
- `clientSeq`：该实例单调递增序号。
- `connectionId`：一次 WebSocket 连接。

去重键为 `(document_id, client_instance_id, client_seq)`。不能只用 `userId + seq`，因为一个用户可以同时开多个标签页。

### 5.2 控制帧与数据帧

R0.1 为便于调试：

- JSON 控制帧：`AUTH/JOIN/LEAVE/ACK/ERROR/RESYNC_REQUIRED/PING/PONG`。
- Binary 数据帧：固定小头部 + Yjs update payload。

R0.4 再评估是否统一到 Protobuf。不要在尚未测出 JSON 控制帧开销前过早设计复杂协议。

建议的数据帧元数据：

```text
protocolVersion
frameType
documentId
clientInstanceId
clientSeq
ownerEpoch
serverSeq（服务端返回时存在）
payloadLength
payloadChecksum
yjsUpdateBytes
```

### 5.3 一次编辑的完整生命周期

```mermaid
sequenceDiagram
    participant C as Browser
    participant G as Realtime Gateway
    participant O as Document Owner
    participant M as PostgreSQL
    participant P as Peer Gateways

    C->>C: Yjs local transaction + IndexedDB pending update
    C->>G: UPDATE(clientInstanceId, clientSeq, bytes)
    G->>O: Route by documentId and ownerEpoch
    O->>O: auth/rate/size/dedupe checks
    O->>M: append op batch + advance stream head
    M-->>O: commit(serverSeq)
    O-->>G: ACK(serverSeq)
    O-->>P: one broadcast per gateway
    G-->>C: ACK/BROADCAST
    C->>C: remove pending update after ACK
```

关键保证：

- **ACK 只在持久化提交后发送。**
- 提交后 ACK 丢失：客户端重发，数据库唯一键命中，服务端返回原 `serverSeq`。
- 提交前 owner 崩溃：没有 ACK，客户端重发给新 owner。
- 网络为 at-least-once，存储效果靠幂等键做到 exactly-once effect。

### 5.4 加入与重连，避免丢失窗口

`JOIN(documentId, lastSeenServerSeq)` 作为 owner 事件串行处理：

1. 验证权限。
2. 读取当前 durable high watermark `H`。
3. 把连接注册为 `CATCHING_UP`，期间把 `>H` 的实时消息放入小型 connection buffer。
4. 返回最新 snapshot，以及 snapshot 后到 `H` 的 update batches；或只返回 `lastSeenServerSeq` 后的批次。
5. 客户端应用并发送 `SYNCED(H)`。
6. owner 冲刷 buffer，连接转为 `LIVE`。

如果日志已经被清理或 buffer 超限，返回 `RESYNC_REQUIRED`，客户端重新获取 snapshot。不要尝试无限缓存慢客户端。

### 5.5 Presence

Yjs awareness 是临时状态，官方协议默认通过递增 clock 和周期广播判断在线，不属于持久文档内容。设计原则：

- cursor/selection 只驻留 owner 和 gateway 内存，不逐次写 Redis。
- 位置更新限频，例如 10–20 Hz；空闲后进一步降频。
- 只保留每个客户端最新 presence，旧消息可以覆盖或丢弃。
- Redis 只维护粗粒度在线摘要和 TTL，供 Workspace 成员列表等非实时页面查询。
- 节点崩溃后依靠 TTL 和连接重建自然清理。

### 5.6 背压和慢客户端

每个连接必须有 outbound byte budget，而不是无限队列：

- presence：永远只保留最新值。
- 文档 update：短窗口内可批量合并；超过硬阈值则断开并要求 snapshot resync。
- 控制帧/ACK：高优先级。
- gateway 指标记录 queue bytes、drop 次数、slow consumer disconnect。
- Netty handler 不得在 EventLoop 上执行 JDBC、RPC 阻塞调用或 Yjs materialize。

### 5.7 Fan-out 优化

owner 不向每个远端连接发送一条内部 RPC，而是：

```text
owner
  ├─ 一份 update → gateway A → A 本地 300 个连接
  ├─ 一份 update → gateway B → B 本地 350 个连接
  └─ 一份 update → gateway C → C 本地 350 个连接
```

跨节点开销与“订阅该文档的 gateway 数”相关，本地 fan-out 才与连接数相关。热点文档的主要指标应是 `delivered bytes/s`，不能只看入口 QPS。

---

## 6. 持久化、快照和恢复

### 6.1 三种版本不要混淆

- Yjs state vector：CRDT 内部各 client clock 的集合。
- `serverSeq`：ConcordiaCloudCowork 给耐久批次分配的连续日志序号。
- user version：用户手动命名或系统定期创建的业务版本。

三者用途不同，字段命名也必须不同。

### 6.2 建议的表

```sql
document_stream_head(
  document_id       bigint primary key,
  owner_node_id     varchar(64),
  owner_epoch       bigint not null,
  lease_until       timestamptz(3),
  next_server_seq   bigint not null,
  current_snapshot_id bigint,
  updated_at        timestamptz(3) not null
)

document_operation_batch(
  id                 bigint primary key,
  document_id        bigint not null,
  server_seq         bigint not null,
  owner_epoch        bigint not null,
  client_instance_id uuid not null,
  client_seq         bigint not null,
  update_bytes       bytea not null,
  byte_size          int not null,
  checksum           bytea not null,
  created_at         timestamptz(3) not null,
  unique(document_id, server_seq),
  unique(document_id, client_instance_id, client_seq)
)

document_snapshot(
  id                 bigint primary key,
  document_id        bigint not null,
  last_server_seq    bigint not null,
  yjs_state_bytes    bytea not null,
  state_vector_bytes bytea,
  schema_version     int not null,
  checksum           bytea not null,
  status             varchar(16) not null,
  object_key         varchar(512),
  created_at         timestamptz(3) not null,
  unique(document_id, last_server_seq)
)
```

大 snapshot 最终放 S3，PostgreSQL 只保留元数据和小对象；R0.2 可先把 blob 放 PostgreSQL，等接口稳定后迁移。

### 6.3 写入策略

- 浏览器端将同一输入事务自然生成的 update 发送，不要每个字符人为构造业务操作。
- owner 可按 20–50 ms 或 64 KiB 做耐久批次，具体值由基准决定。
- 每批在一个数据库事务内：校验 epoch、推进 `next_server_seq`、插入 operation、必要时写 outbox。
- `update_bytes` 设置单帧和单批上限，防止授权用户用超大 CRDT update 打爆内存。

### 6.4 无长锁快照算法

1. 读取当前已验证 snapshot `S(baseSeq)`。
2. 读取 durable high watermark `targetSeq`。
3. 获取 `(baseSeq, targetSeq]` 的 operation batches。
4. codec-worker 合并并加载 Y.Doc，执行 GC/materialize/schema 校验。
5. 写入 `snapshot(targetSeq, checksum, status=VERIFYING)`。
6. 在独立 Y.Doc 中重新加载快照并校验内容摘要。
7. CAS 更新 current snapshot 指针，状态改为 `VALID`。
8. 只清理早于“倒数第二个 VALID snapshot”的日志，并保留审计所需窗口。

步骤 2 以后产生的新操作不受影响，它们自然留在 `targetSeq` 之后。

### 6.5 恢复算法

owner 启动文档会话时：

1. 取得新 epoch lease。
2. 加载 current VALID snapshot。
3. 回放 snapshot `last_server_seq` 之后的 operation batches。
4. codec-worker 校验最终状态，计算 materialized hash。
5. 会话进入 `READY`，gateway 才能完成 JOIN。
6. 恢复耗时、回放条数和字节数必须记录指标。

恢复失败时文档进入 `QUARANTINED`，禁止继续写，保留原始 update 供排查；不能静默跳过坏日志。

---

## 7. 文档归属、路由与故障转移

### 7.1 分阶段实现

#### R0.1–R0.2

单 collaboration node，不做伪分布式。先证明可靠协议。

#### R0.3

- Nacos 提供节点发现，不作为强一致 owner 真相源。
- gateway 用 rendezvous hashing 选 owner 候选。
- 候选节点通过 PostgreSQL CAS 取得 lease，并生成更大的 epoch。
- gateway 缓存 `(documentId → nodeId, epoch)`，遇到 `NOT_OWNER` 立即刷新。
- 每次耐久批次写入都携带 epoch，并由数据库条件更新阻止 stale owner。

### 7.2 Lease 规则

- 使用数据库时间而非应用机器时间判断过期。
- lease 续期与数据写入分开监控。
- owner 在剩余安全时间不足时停止接收新写入，只允许完成在途事务。
- GC pause 或网络抖动后恢复的旧 owner 必须先重新确认 epoch。
- failover 测试必须覆盖“旧 owner 仍活着但数据库连接恢复”的 split-brain 场景。

### 7.3 不用 Redisson 锁做 owner 正确性根基

Redis/Redisson 锁适合“同一任务避免重复执行”这类可补偿工作，例如普通快照调度；它不应单独承担文档主节点 fencing。锁过期后旧持有者仍可能继续运行，而 fencing token 能让最终存储明确拒绝旧 owner。

---

## 8. 业务数据模型

### 8.1 身份与租户

```text
user
user_credential
refresh_session
workspace
workspace_member
workspace_invitation
```

每个租户资源表都显式带 `workspace_id`。所有 repository 查询必须包含租户条件，并用越权集成测试证明不能横向访问。

### 8.2 文档与协作

```text
document                  元数据、owner、状态、标题投影
document_permission       文档级覆盖权限
document_stream_head      owner/epoch/sequence/snapshot 指针
document_operation_batch  耐久增量
document_snapshot         快照
document_named_version    用户可见版本
document_projection       materialized JSON/text/hash
comment                   评论线程
comment_anchor            Y.RelativePosition bytes
```

### 8.3 工作管理

```text
task
task_assignee
task_activity
notification
notification_delivery
```

### 8.4 文件

```text
file_object           逻辑文件与 object key
file_blob             hash、size、storage provider
multipart_upload      上传会话
multipart_part        分片 ETag
file_reference        文档/评论/任务引用
```

“秒传”只能在同一租户或明确授权范围内复用 blob，不能通过 hash 让用户推断其他租户是否拥有某文件。

### 8.5 预约

```text
reservation_resource
reservation_campaign
reservation_inventory
reservation_order
reservation_request
reservation_compensation
```

### 8.6 通用数据库规则

- DDL 由 Flyway 管理，禁止运行时自动改表。
- 所有唯一业务条件落唯一索引，不只写 `if exists`。
- 时间使用 `timestamptz(3)`，数据库会话时区固定为 UTC。
- API 列表默认 cursor/keyset pagination；只在后台小表使用深 offset。
- 软删除只用于确有恢复需求的聚合，不全表滥用 `deleted=0`。
- 业务事务内不进行不受控远程调用。
- 用 `EXPLAIN ANALYZE` 和真实数据分布验证索引，不凭列名猜索引。

---

## 9. 权限与安全设计

### 9.1 权限模型

第一版采用层级 RBAC：

```text
Workspace Owner > Admin > Editor > Viewer
Document permission 可在 Workspace 基础上做显式覆盖
```

权限决策输入至少包含：

- `userId`
- `workspaceId`
- `documentId/resourceId`
- action：`READ/COMMENT/EDIT/MANAGE/SHARE`
- membership status 和 permission version

ABAC 只在后期加入诸如“文档敏感级别、部门、时间窗口”时实现。

### 9.2 JWT 与刷新令牌

- access token 短时有效，建议 10–15 分钟。
- 使用非对称签名、`kid` 与 JWKS；resource service 本地校验 `iss/aud/exp/nbf/signature`。Spring Security 已原生支持基于 issuer/JWK Set 的资源服务器校验。
- refresh token 是高熵随机值，只在服务端保存 hash；使用 token family、轮换和 reuse detection。
- Web 端 refresh token 放 `HttpOnly + Secure + SameSite` cookie，access token 只放内存。
- WebSocket 不把长期 JWT 放 query string。先通过 HTTPS 换取 30 秒、单次使用的 WS ticket，再升级连接。
- 检查 `Origin`，限制允许的子协议和帧大小。

### 9.3 长连接权限撤销

只在握手时鉴权是不够的：

1. JOIN 时查询/缓存权限及 `permissionVersion`。
2. 成员或文档权限变更后发布 `PermissionChanged`。
3. owner 重新评估对应会话；降为 Viewer 或关闭连接。
4. 缓存只作为加速，事件丢失时靠短 TTL 和周期复核兜底。

### 9.4 Yjs opaque update 的安全限制

Java 无法直接理解 update 语义，因此必须诚实记录以下边界：

- Java 能做房间级授权、大小/频率/配额、checksum、去重和审计。
- 文档 schema 与内容级校验由 codec-worker materialize 后完成。
- 若产品要求恶意 Editor 的每个 update 都在落库前被严格语义验证，codec-worker 必须进入同步热路径；会牺牲延迟与可用性，需要单独 ADR 和压测。

---

## 10. 可靠事件、搜索、文件与预约

### 10.1 事件可靠性：先 Outbox，再比较事务消息

文档、任务、评论等 PostgreSQL 事实数据推荐使用 Transactional Outbox：

1. 业务变更与 `outbox_event` 在同一 PostgreSQL 事务提交。
2. relay 发布 RocketMQ。
3. 发布成功后标记 sent；失败重试。
4. 消费者用 `(consumer_group, event_id)` 唯一键幂等。

这样比在每个服务中混用不同可靠发送技巧更容易证明。预约模块再单独实现 RocketMQ transaction message 对照实验，比较恢复流程、吞吐和运维复杂度。

统一事件信封：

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
  "traceId": "...",
  "data": {}
}
```

### 10.2 搜索

- PostgreSQL/CRDT snapshot 是事实源，Elasticsearch 是可重建投影。
- codec-worker 在 snapshot 或防抖 materialize 时输出标题、纯文本、block 摘要。
- Search consumer 按 `aggregateVersion` 忽略旧事件。
- 搜索结果必须再次经过权限过滤，不能因索引延迟泄露文档。
- 提供全量 reindex job，并验证删除/权限变更。
- 中文分词插件版本必须与 ES 精确版本一致；若插件不兼容，先用内置 analyzer 完成流程，不阻塞主线。

### 10.3 文件服务

应用只依赖 `ObjectStoragePort`：

```text
initMultipart
signUploadPart
completeMultipart
abortMultipart
headObject
signDownload
deleteObject
```

浏览器通过预签名 URL 直传 S3，业务服务不转发大文件字节。完成上传时校验：

- upload session 所属用户/租户；
- part 列表与 ETag；
- 总大小、声明 MIME、服务端探测 MIME；
- hash 与配额；
- 状态机只能 `INIT → UPLOADING → COMPLETED/ABORTED`。

定时清理未完成 multipart，异步做病毒扫描/预览生成。

### 10.4 高并发预约

目标场景：10,000 请求竞争 100 个内部培训、会议室或 GPU 时段名额。

推荐状态机：

```text
REQUESTED → HELD → CONFIRMED
                 ↘ EXPIRED / CANCELLED / COMPENSATING
```

实现步骤：

1. API 要求 `Idempotency-Key`。
2. Sentinel 对活动维度限流，不只按 IP。
3. Redis Lua 原子完成：检查用户是否重复、检查库存、扣减、写 hold token 与过期时间。
4. 可靠发布 reservation request；若 MQ 发送失败，补偿扫描器能从 Redis/DB 状态发现并重投。
5. consumer 用唯一索引 `(campaign_id, user_id)` 和 `request_id` 幂等落库。
6. 延迟消息触发过期释放；定时对账作为最终兜底。
7. Redis 库存与 PostgreSQL confirmed 数量定期核对。

必须注入并验证：MQ 不可用、重复请求、consumer 重启、延迟消息重复、Redis 主从切换、DB 超时。

### 10.5 调度

- 小规模单实例维护任务先用 Spring Scheduler。
- 需要分片、失败重试、可视化运维的任务再迁入 XXL-JOB。
- 精确到某业务对象的短期到期事件优先用 RocketMQ delay message。
- 周期性扫描、对账、历史归档用 XXL-JOB。

---

## 11. 可观测性与性能工程

### 11.1 指标

#### Realtime Gateway

- `ws_connections{node}`
- `ws_handshake_total{result}`
- `ws_inbound_bytes_total` / `ws_outbound_bytes_total`
- `ws_connection_outbound_queue_bytes`
- `ws_slow_consumer_disconnect_total`
- `presence_updates_dropped_total`

#### Collaboration Node

- `document_sessions_active`
- `document_owners_active`
- `document_update_received_total`
- `document_update_deduplicated_total`
- `document_persist_latency_seconds`
- `document_broadcast_latency_seconds`
- `document_recovery_seconds`
- `snapshot_age_seconds`
- `snapshot_backlog_total`
- `owner_lease_renew_failure_total`
- `stale_epoch_rejected_total`

#### Async

- outbox pending/age
- MQ consumer lag/retry/DLQ
- ES projection lag
- unfinished multipart age
- reservation compensation backlog

P95/P99 使用 histogram，不在应用端预先计算百分位后再聚合。

### 11.2 日志与 trace

- JSON structured logging。
- 所有请求携带 `traceId`；WebSocket 每条 update 另有 `operationId`。
- 日志包含 `documentId` 时做采样/脱敏，不打印 update bytes、JWT、密码和文件签名 URL。
- REST 用 OpenTelemetry/Micrometer tracing；WebSocket 自定义 span 只采样关键生命周期，不能每个 presence 都产生 span。
- 基础 profile：Prometheus + Grafana + Tempo/OpenTelemetry Collector。
- SkyWalking 作为 advanced observability lab，和 OTel profile 二选一运行，不在 16 GB 机器上常驻两套 APM。

### 11.3 性能目标是验收门，不是简历数字

在当前 16 GB 开发机上的初始门槛：

| 场景 | R0.2 门槛 | R0.3 挑战目标 |
|---|---:|---:|
| 空闲 WebSocket | 500 | 2,000+，以实际资源为准 |
| 活跃编辑者 | 20 × 2 update/s | 100 × 2 update/s |
| 单热点文档 | 20 人 | 100 编辑 + 400 查看模拟 |
| durable ACK P95 | < 150 ms | < 100 ms |
| owner 故障恢复 | < 10 s | < 5 s |
| 已 ACK 更新丢失 | 0 | 0 |
| 重复存储效果 | 0 | 0 |

这些只是测试门槛。最终报告必须记录硬件、JVM 参数、数据大小、连接数、编辑比例、消息大小、测试时长、错误率、P50/P95/P99 和带宽。

### 11.4 测试金字塔

- 单元测试：领域状态机、权限矩阵、协议 codec、去重。
- 属性测试：同一组 Yjs updates 乱序/重复应用后收敛。
- 集成测试：Testcontainers 启动 PostgreSQL/Redis/RocketMQ 等真实依赖。
- 契约测试：REST OpenAPI、gRPC proto、事件 schema 兼容。
- 端到端：Playwright 启动两个浏览器编辑同文档。
- 负载测试：Gatling 或 k6 WebSocket client，不使用完整浏览器堆连接。
- 故障测试：进程 kill、数据库延迟、网络断开、MQ 停机、旧 owner 复活。
- JVM 实验：JFR、GC log、heap dump、Netty direct memory、G1/ZGC 对比。

---

## 12. 技术栈基线

| 层 | 选择 | 进入时间 | 说明 |
|---|---|---|---|
| JDK | Java 21 LTS | Day 1 | 通过 Maven toolchains 固定 |
| 构建 | Maven 3.9.x | Day 1 | 当前机器已安装 |
| 后端 | Spring Boot 4.0.x 候选线 | Phase 1 | Phase 0 按 SCA 官方矩阵锁定精确 patch |
| 微服务 | Spring Cloud 2025.1.x + SCA 2025.1.x 候选线 | Phase 5 | BOM 锁定，不写 latest，不跨矩阵混搭 |
| REST | Spring MVC + OpenAPI | Phase 1 | 控制面 |
| 实时 | Netty WebSocket | Phase 2 | 数据面 |
| 内部流 | gRPC bidirectional stream | Phase 4 | gateway ↔ owner |
| ORM/SQL | MyBatis + Flyway | Phase 1 | SQL 可见、迁移可审计 |
| 数据库 | PostgreSQL 18.6 | Phase 1 | 单数据库起步，按所有权逐步分离 schema/role |
| 缓存 | Redis 8 / Valkey profile | Phase 3 | 缓存、ticket、粗 presence |
| MQ | RocketMQ 5.3.x | Phase 5 | 与 SCA BOM 对齐 |
| 搜索 | Elasticsearch + official Java client | Phase 5 | 精确版本锁定 |
| 对象存储 | S3 API；RustFS dev profile | Phase 6 | provider 可替换 |
| 调度 | XXL-JOB | Phase 7 | 不提前引入 |
| 指标 | Micrometer + Prometheus + Grafana | Phase 2/8 | 核心指标先行 |
| Trace | OpenTelemetry + Tempo | Phase 8 | SkyWalking 另设实验 profile |
| 前端 | React + TypeScript + Vite | Phase 1 | 不追求复杂 UI |
| 编辑器 | Tiptap 3 + Yjs 13 + y-indexeddb | Phase 2 | 版本锁定 |
| 测试 | JUnit 5, AssertJ, Testcontainers, Playwright | 全程 | 自动化证据 |

---

## 13. 仓库结构

推荐 monorepo，便于一次提交同步协议与测试：

```text
ConcordiaCloudCowork/
├─ README.md
├─ pom.xml
├─ backend/
│  ├─ platform-bom/
│  ├─ shared-kernel/              # 只放真正稳定的跨服务约定
│  ├─ protocol/                   # gRPC proto、事件 schema、WS frame
│  ├─ core-service/               # 初期模块化单体
│  ├─ realtime-gateway/
│  ├─ collaboration-node/
│  ├─ identity-service/           # 后期从 core 提取
│  ├─ workspace-service/
│  ├─ document-service/
│  ├─ search-service/
│  ├─ file-service/
│  └─ reservation-service/
├─ web/
├─ codec-worker/
├─ deploy/
│  ├─ compose/
│  │  ├─ compose.core.yml
│  │  ├─ compose.async.yml
│  │  ├─ compose.observability.yml
│  │  └─ .env.example
│  └─ k8s/                        # R1.0 后再建
├─ tests/
│  ├─ e2e/
│  ├─ contract/
│  ├─ load/
│  └─ chaos/
└─ docs/
   ├─ adr/
   ├─ architecture/
   ├─ runbooks/
   ├─ benchmarks/
   └─ interview/
```

`shared-kernel` 禁止放通用 Service/DAO/实体。微服务共享的是 schema、观测约定和少量 value object，不是共享数据库模型。

---

## 14. 本机环境审计与启动策略

调研时检测到：

| 项目 | 当前状态 | 动作 |
|---|---|---|
| Git | 2.51.0 | 可用 |
| Maven | 3.9.12 | 可用 |
| Java | Maven 当前使用 Oracle JDK 25.0.1 | 另装 JDK 21，并配置 Maven toolchains |
| Node.js | 24.12.0 | 可用，项目通过版本文件固定 |
| npm | 11.6.2 | 可用；可选 pnpm，但不要为工具切换阻塞 |
| Gradle | 未安装 | 不需要，选择 Maven |
| Docker/Compose | 未安装或不在 PATH | Phase 0 必须补齐 |
| 内存 | 约 16 GB | 必须使用 Compose profiles，不常驻全套中间件 |

### 14.1 Compose profiles

```text
core:          PostgreSQL + Redis + Nacos
collaboration: core + app services + codec-worker
async:        core + RocketMQ + Elasticsearch
file:         core + RustFS
observe:      app + Prometheus + Grafana + Tempo
full:         仅集成验收短时运行
```

当前机器上 Elasticsearch heap 可从 768 MiB 起，PostgreSQL `shared_buffers` 可从 256 MiB 起；这些是开发值，不是生产建议。压测时关闭 IDE 无关插件、浏览器多余标签和不参与测试的 profile，并记录实际内存。

---

## 15. 逐阶段实施计划

以下工时按个人开发估算。核心 MVP 约 150–220 小时；达到可信 R1.0 约 350–500 小时。若每周投入 15–20 小时，合理周期是 18–24 周。不要用“两个周末做完微服务平台”作为计划。

### Phase 0：环境、问题定义与决策基线（12–18h）

#### 操作步骤

- [ ] 安装 Temurin/其他发行版 JDK 21；创建 `~/.m2/toolchains.xml`，确保 `mvn` 编译目标明确为 21。
- [ ] 在 WSL2 中安装 Docker Engine + Compose plugin，验证 Linux containers；Docker Desktop 只作为可选替代，不同时维护两个 daemon。
- [ ] 先建立 `.editorconfig`、`.gitattributes`、`.gitignore`；Git 仓库可在工程骨架跑通后再初始化。
- [ ] 创建 Maven 父工程、Web/codec-worker 空目录。
- [ ] 建立 `docs/adr`，先写：技术目标、Yjs 边界、单写者语义、存储事实源四篇 ADR。
- [ ] 写 6 个核心用户故事和明确非目标。
- [ ] 建立 issue/里程碑：R0.1–R1.0。
- [ ] CI 只做 compile、unit test、format check；不要第一天配置复杂部署。

#### 验收门

新机器按 README 可在 30 分钟内完成工具验证；所有版本均有明确锁定位置；没有 `latest` 镜像。

### Phase 1：控制面最小闭环（30–45h）

#### 操作步骤

- [ ] 建 `core-service`，内部用 package/module 分隔 identity、workspace、document。
- [ ] Flyway 创建 user/workspace/member/document 表与索引。
- [ ] 完成注册、登录、refresh rotation、登出、JWKS。
- [ ] 完成 Workspace CRUD、邀请、角色变更。
- [ ] 完成文档元数据 CRUD 和 cursor pagination。
- [ ] Spring Security method/API authorization；写横向越权测试。
- [ ] 统一错误响应、request ID、审计字段、OpenAPI。
- [ ] React 实现极简登录、Workspace、文档列表和空编辑器页。
- [ ] Testcontainers 验证 PostgreSQL 迁移、唯一索引和事务。

#### 验收门

- Viewer 不能创建/修改文档；Editor 不能管理成员；跨 Workspace ID 猜测全部返回不可访问。
- refresh token 重放被识别并使 token family 失效。
- 从空数据库启动会自动迁移，重复启动安全。

### Phase 2：单节点实时协作纵切 R0.1（45–65h）

#### 操作步骤

- [ ] 做一个最小 Hocuspocus/y-websocket 对照 PoC，只用于理解协议和验证 Tiptap/Yjs UI，完成后不作为主服务。
- [ ] 定义自有 WS 控制帧、binary update 帧和错误码。
- [ ] collab-node 使用 Netty 接受 WS、WS ticket 鉴权、JOIN/LEAVE/PING。
- [ ] 浏览器实现 custom provider：监听 Yjs update、发送、接收、apply。
- [ ] 使用 y-indexeddb 保存本地文档和 pending update。
- [ ] 同进程 `DocumentSession`：连接集合、队列、serverSeq、dedupe map。
- [ ] 两浏览器实时更新、awareness 光标和只读模式。
- [ ] 限制帧大小、每连接速率和 outbound queue。
- [ ] 接入基础 Micrometer 指标和 JFR 启动参数。

#### 验收门

- 两浏览器同时编辑 10 分钟后内容一致。
- update 重复、乱序和网络延迟不会造成最终分叉。
- Viewer 发送写帧会被拒绝并记安全日志。
- 慢客户端超过队列阈值被要求 resync，不拖慢其他用户。

### Phase 3：可靠持久化与恢复 R0.2（40–60h）

#### 操作步骤

- [ ] 实现 stream head、operation batch、snapshot 表。
- [ ] ACK 改为数据库提交后发送。
- [ ] 数据库唯一键实现重发去重，并写 crash-window 测试。
- [ ] 实现 JOIN high watermark、catch-up buffer、RESYNC_REQUIRED。
- [ ] codec-worker 实现 merge、GC、state vector、materialize、schema validate。
- [ ] 实现无长锁 snapshot 算法与校验。
- [ ] 实现 owner 启动恢复和文档 quarantine。
- [ ] 评论使用 RelativePosition，并测试编辑后锚点。
- [ ] 权限变更事件使现有 WS 会话降权或关闭。
- [ ] 为快照、回放、去重、恢复建立 dashboard。

#### 故障测试

- [ ] commit 前 kill owner。
- [ ] commit 后、ACK 前 kill owner。
- [ ] snapshot 写入一半 kill worker。
- [ ] snapshot 完成但 pointer CAS 前失败。
- [ ] operation 重复 2 次、乱序 10 次。
- [ ] 数据库短暂不可用后恢复。

#### 验收门

任何已收到 ACK 的 update 在重启后都存在；未 ACK update 通过客户端重发恢复；重复存储效果为零；旧 snapshot/日志损坏能被 checksum 发现。

### Phase 4：网关拆分与双节点故障转移 R0.3（50–75h）

#### 操作步骤

- [ ] 从 collab-node 拆出 realtime-gateway。
- [ ] 定义 gateway ↔ node gRPC 双向流和 backpressure。
- [ ] Nacos 注册 gateway/collaboration node。
- [ ] 实现 rendezvous hash 候选选择和 route cache。
- [ ] 实现 PostgreSQL lease、epoch 递增和写入 fencing。
- [ ] 两个 collab node 运行，不同文档分布到不同节点。
- [ ] owner graceful drain：停止新 JOIN、转移文档、等待在途提交。
- [ ] owner crash 后 gateway 自动刷新路由并让客户端恢复。
- [ ] 跨 gateway 只发一份文档 update，再本地 fan-out。
- [ ] 用 Toxiproxy/脚本注入网络分区和延迟。

#### 验收门

- 旧 owner 复活后写入被数据库拒绝，`stale_epoch_rejected_total` 增加。
- 任一 owner 被 kill，已 ACK 数据零丢失，客户端无需刷新页面即可恢复或明确收到 resync。
- gateway 任一实例下线只影响其连接，客户端可重连其他实例。

### Phase 5：可靠事件与搜索 R0.4（40–60h）

#### 操作步骤

- [ ] 引入 RocketMQ 与 outbox 表/relay。
- [ ] 定义事件 schema versioning 与兼容测试。
- [ ] Search consumer 做幂等表和 retry/DLQ。
- [ ] codec materialize 防抖生成 projection 事件。
- [ ] Elasticsearch 索引文档、任务、评论；实现中文基本查询、高亮和 cursor。
- [ ] 权限过滤和权限变更后的索引更新。
- [ ] 全量 reindex 与 alias 切换。
- [ ] 模拟 consumer 停机和积压，记录追平时间。

#### 验收门

停止 ES/consumer 不影响编辑；恢复后索引最终追平；重复/乱序事件不会让旧版本覆盖新版本；索引可完全重建。

### Phase 6：S3 文件服务（30–45h）

#### 操作步骤

- [ ] 定义 provider-neutral `ObjectStoragePort`。
- [ ] RustFS dev profile；AWS SDK v2 S3 client 使用自定义 endpoint。
- [ ] 预签名直传、小文件上传、multipart upload、complete/abort。
- [ ] upload session 状态机与租户配额。
- [ ] SHA-256 去重；同租户秒传，跨租户不泄露存在性。
- [ ] unfinished multipart 清理。
- [ ] 文件引用计数/延迟删除，避免文档仍引用时删除 blob。
- [ ] 注入上传中断、重复 complete、错误 ETag、过期 URL。

#### 验收门

1 GB 测试文件可以断点续传；业务服务内存不会随文件大小线性增长；切换 S3 provider 不改领域代码。

### Phase 7：预约与延迟任务（35–55h）

#### 操作步骤

- [ ] 建资源/活动/库存/订单/请求状态机。
- [ ] Sentinel 活动维度限流。
- [ ] Redis Lua 做去重、预扣、hold token。
- [ ] RocketMQ 异步持久化、consumer 幂等和 DLQ。
- [ ] delay message 释放超时 hold；XXL-JOB 做最终对账。
- [ ] 实现 MQ transaction message 对照分支并写 ADR 比较 outbox。
- [ ] Gatling/k6 模拟 10,000 请求竞争 100 库存。

#### 验收门

confirmed 不超过库存；同用户至多一个成功订单；任何失败路径最终能确认、过期或补偿，不永久卡在中间态。

### Phase 8：可观测性、压测与 JVM（45–65h）

#### 操作步骤

- [ ] Prometheus/Grafana/Tempo profile 和核心 dashboard。
- [ ] 建立 WebSocket、owner、snapshot、MQ、ES、DB 指标。
- [ ] 固定负载模型并保存脚本、seed 和环境信息。
- [ ] 依次测 idle connection、active update、hot document、many documents。
- [ ] 使用 JFR/async-profiler 分析 CPU/分配热点。
- [ ] 记录 heap/direct memory；验证 ByteBuf leak detector。
- [ ] 用相同负载比较 G1/ZGC，不预设胜者。
- [ ] 优化一次 batching、buffer 或 SQL，并保存 before/after 报告。
- [ ] SkyWalking 单独 profile 做 APM 对照实验。

#### 验收门

报告可一键复现；所有性能数字附带环境和错误率；优化结论有证据，不只贴 Grafana 截图。

### Phase 9：服务拆分、部署与面试交付 R1.0（45–65h）

#### 操作步骤

- [ ] 根据真实模块耦合提取 identity/workspace/document 等服务；没有收益的模块保留在同一服务。
- [ ] 本地单 PostgreSQL 实例、每服务独立 schema/user，禁止跨 schema join。
- [ ] API Gateway、Nacos config/discovery、Sentinel fallback。
- [ ] Docker 镜像非 root、health/readiness、优雅关闭。
- [ ] Compose profiles 和 `.env.example`，秘密不入库。
- [ ] CI 跑 unit/integration/contract；每日或手动跑 E2E/load。
- [ ] 生成 SBOM，做依赖/镜像漏洞扫描。
- [ ] 写 runbook：DB/MQ/ES/owner 故障怎么判断和恢复。
- [ ] 录制 5–8 分钟演示视频。
- [ ] 写架构总览、关键 ADR、压测报告、事故复盘、简历 bullets。

#### 验收门

陌生人只看 README 能启动核心 profile、完成双人编辑、执行一条故障演练并找到结果报告。

### Phase 10：可选深化，不阻塞 R1.0

- ShardingSphere：只有当 operation 表数据量和查询计划形成真实问题时实验。
- Kubernetes：在 Compose 稳定后做单机 kind/k3d 部署、HPA、PDB、滚动升级。
- AI：先摘要/标题，再 RAG，最后 Agent；AI 只能通过受权限保护的后端工具调用业务能力。
- Block/subdocument 分片：以首屏时间、内存和 fan-out 指标触发。
- Rust/Yrs codec：与 TypeScript worker 对比吞吐、内存和部署复杂度。

---

## 16. Java 后端知识点到项目证据映射

| 知识域 | 项目落点 | 必须留下的证据 |
|---|---|---|
| Java 集合/并发 | DocumentSession、连接表、MPSC 队列 | 线程模型图、竞态测试 |
| ThreadPoolExecutor | snapshot、文件解析、通知 | 队列/拒绝策略实验 |
| JVM | WS 连接、ByteBuf、Yjs update bytes | JFR、GC、heap/direct memory 报告 |
| Netty/NIO | realtime-gateway | EventLoop 不阻塞验证、背压测试 |
| Spring Security | JWT/JWKS、方法鉴权、租户权限 | 越权与 token 重放测试 |
| Spring Cloud | Gateway、Nacos、Sentinel、OpenFeign/gRPC | 服务发现与故障降级演练 |
| PostgreSQL | op log、outbox、权限、预约 | DDL、EXPLAIN ANALYZE、事务测试 |
| Redis | WS ticket、缓存、预约 Lua、粗 presence | Lua 原子性、热点/失效实验 |
| RocketMQ | outbox relay、搜索、通知、预约 | 重复/积压/DLQ/事务消息实验 |
| 分布式 | owner lease、epoch、幂等、最终一致 | split-brain 与恢复报告 |
| Elasticsearch | 可重建搜索投影 | 乱序版本保护、reindex |
| 文件 | multipart、预签名、秒传 | 中断续传与大文件内存曲线 |
| 调度 | snapshot、对账、清理 | XXL-JOB vs delay message ADR |
| 可观测性 | metrics/log/trace | dashboard、告警、runbook |
| DevOps | Compose、CI、镜像、K8s 可选 | 一键启动、流水线、SBOM |
| AI | 后期 RAG/Agent | 权限隔离、引用来源、工具审计 |

---

## 17. 风险登记表

| 风险 | 概率/影响 | 预警信号 | 应对 |
|---|---|---|---|
| 范围膨胀 | 高/高 | 主线未恢复就开始 AI/K8s | 严格遵守阶段门 |
| Java 无法解释 Yjs update | 高/中 | 需要同步 schema 校验 | codec 热路径 ADR；必要时 Yrs sidecar |
| 自定义 provider 出错 | 中/高 | 重连分叉、丢 ACK | property/E2E/crash-window 测试 |
| 假单写者导致双写 | 中/高 | 节点抖动后两个 owner | DB lease + fencing，不只 hash/Redis 锁 |
| 热点 fan-out 爆内存 | 中/高 | outbound queue 持续增长 | 每 gateway 一份广播、预算、断开重同步 |
| operation log 无限增长 | 高/中 | snapshot lag 增大 | bytes/ops 双阈值、校验后清理 |
| Redis presence 热 key | 中/中 | 心跳写 QPS 异常 | cursor 留内存，只汇总在线摘要 |
| MQ 重复/乱序 | 高/中 | ES 回退、重复通知 | eventId 幂等 + aggregateVersion |
| S3 实现变动 | 中/中 | 本地镜像/许可不可用 | provider-neutral adapter；RustFS profile |
| 16 GB 本机资源不足 | 高/中 | swap/GC 抖动 | Compose profiles，分开做异步/APM实验 |
| 简历数字失真 | 中/高 | 无脚本/环境说明 | 数字只从 versioned benchmark report 引用 |

---

## 18. 每个功能的标准开发循环

以后每个 issue 按同一模板推进：

1. 写用户场景和失败场景。
2. 写不变量，例如“ACK 后不可丢”“库存不可为负”。
3. 记录候选方案、取舍和 ADR 是否需要。
4. 先写接口/事件/schema，再写实现。
5. 写单元和集成测试。
6. 加指标、结构化日志和错误码。
7. 跑正常路径。
8. 注入至少一个失败。
9. 记录测量结果和已知限制。
10. 更新 README/runbook/面试笔记。

Definition of Done：代码能跑只是第 5–7 步，不是完成。

---

## 19. 第一周可以直接照做的清单

### Day 1：环境

- IDEA 使用项目 JDK 21；在 WSL2 中安装 Docker Engine + Compose plugin。
- Windows/IDEA 负责 Java 调试，WSL Docker 负责 PostgreSQL、Nacos 和后续基础设施。
- 验证 IDEA 项目 SDK、`docker version`、`docker compose version`；Git 仓库稍后初始化。

### Day 2：仓库和质量门

- 建 Maven 父工程、`core-service`、`web`、`codec-worker`。
- 配置 formatter、compiler release 21、Surefire、JaCoCo 基线。
- GitHub Actions/其他 CI 运行编译与单测。

### Day 3：数据库和身份骨架

- Compose 默认启动 PostgreSQL，并提供按需启动的 Nacos profile；Java 应用仍由 Windows IDEA 启动。
- Flyway 建 user/refresh_session。
- 注册、密码 hash、登录接口；先不发复杂权限。

### Day 4：Token 与安全测试

- RSA/EC key、JWKS、access/refresh rotation。
- 测试过期、错误 audience、refresh reuse。

### Day 5：Workspace

- workspace/member/invitation DDL。
- Owner/Admin/Editor/Viewer 权限矩阵和测试。

### Day 6：Document metadata

- document DDL、CRUD、分页、归档。
- 跨租户越权测试。

### Day 7：复盘而非加组件

- 从空库走完整流程。
- 修 README。
- 写 ADR-001～004。
- 记录本周债务和下周 Phase 2 任务。

---

## 20. 关键决策门

### Gate A：R0.1 后

问题：custom provider 是否在重复、乱序、离线和多标签页下可靠？  
若否：先修协议，不进入持久化和微服务拆分。

### Gate B：R0.2 codec PoC 后

问题：异步 materialize 是否足够，还是必须同步 schema validation？  
默认选择异步；只有明确安全需求和可接受延迟时才把 codec 放热路径。

### Gate C：R0.2 后

问题：PostgreSQL 每批 append 的吞吐和延迟是否满足目标？  
先优化 client/server batching、索引和事务；不要第一反应引入 Kafka/RocksDB。

### Gate D：R0.3 后

问题：控制面模块是否已出现独立扩缩容、发布或数据所有权需求？  
满足才拆服务；不满足继续模块化单体。

### Gate E：R1.0 后

问题：最能提升求职证据的是 AI、K8s、分库分表还是更扎实的故障/性能报告？  
按目标岗位 JD 缺口选择，不能四条同时开工。

---

## 21. 面试交付物

R1.0 仓库至少包含：

- 一页架构总览。
- 8–12 篇关键 ADR。
- WebSocket 协议文档。
- owner/fencing 时序图。
- snapshot/recovery 说明。
- 数据库 ER 图和重点 SQL 的执行计划。
- MQ 可靠性与幂等说明。
- 至少 3 份 benchmark 报告。
- 至少 2 份故障演练/事故复盘。
- 5–8 分钟演示视频。
- 一键启动核心 profile。
- 简历描述中的每个数字到报告的链接。

推荐简历表述模板，数字完成压测后再填：

> 设计并实现 ConcordiaCloudCowork 分布式实时协作平台，以 Netty WebSocket 承载长连接，采用文档级 Single Writer、epoch fencing、Yjs operation log 与可校验 snapshot 实现协作状态的可靠持久化和故障恢复；在 `[硬件/场景]` 下完成 `[连接数/编辑比例]` 压测，durable ACK P99 为 `[实测]`，owner 故障恢复为 `[实测]`，已确认更新零丢失。

第二条可聚焦：

> 基于 Transactional Outbox + RocketMQ 构建可重放事件链路，通过 eventId 幂等与 aggregateVersion 防乱序维护 Elasticsearch 搜索投影，并完成积压、重复消费和全量重建演练。

---

## 22. 参考资料

以下优先选择官方文档和项目一手资料：

1. [Yjs Document Updates](https://docs.yjs.dev/api/document-updates)
2. [Yjs Awareness](https://docs.yjs.dev/api/about-awareness)
3. [Yjs Relative Positions](https://docs.yjs.dev/api/relative-positions)
4. [Yjs Subdocuments](https://docs.yjs.dev/api/subdocuments)
5. [y-websocket scaling suggestions](https://docs.yjs.dev/ecosystem/connection-provider/y-websocket)
6. [y-crdt / Yrs](https://github.com/y-crdt/y-crdt)
7. [Yjs Protocols](https://github.com/yjs/y-protocols)
8. [Tiptap/Hocuspocus Scalability](https://tiptap.dev/docs/hocuspocus/guides/scalability)
9. [Figma: How multiplayer technology works](https://www.figma.com/blog/how-figmas-multiplayer-technology-works/)
10. [Figma: Making multiplayer more reliable](https://www.figma.com/blog/making-multiplayer-more-reliable/)
11. [Spring Cloud Alibaba 2025.x release matrix](https://sca.aliyun.com/en/docs/2025.x/overview/version-explain/)
12. [Spring Boot system requirements](https://docs.spring.io/spring-boot/system-requirements.html)
13. [Spring Security Resource Server JWT](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html)
14. [PostgreSQL versioning policy](https://www.postgresql.org/support/versioning/)
15. [RocketMQ FIFO message](https://rocketmq.apache.org/docs/featureBehavior/03fifomessage/)
16. [RocketMQ transaction message](https://rocketmq.apache.org/docs/featureBehavior/04transactionmessage/)
17. [RocketMQ delay message](https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/)
18. [Elasticsearch Java client compatibility](https://www.elastic.co/docs/reference/elasticsearch/clients/java)
19. [Redis licensing](https://redis.io/legal/licenses/)
20. [MinIO community repository/status](https://github.com/minio/minio)
21. [RustFS S3 compatibility scope](https://github.com/rustfs/rustfs/blob/main/docs/architecture/s3-compatibility-matrix.md)
22. [Prometheus histogram guidance](https://prometheus.io/docs/practices/histograms/)

---

## 23. 当前下一步

本计划的下一实际动作不是再扩充架构，而是执行 **Phase 0**。完成环境后，先创建仓库骨架和 ADR，再进入身份/Workspace/文档元数据闭环。

开始编码前只需要再做一个产品选择：前端采用 React 还是 Vue。该选择不会改变本计划的后端架构；若没有偏好，默认使用 React + TypeScript + Vite，因为 Tiptap/Yjs 示例和测试资料更充足。
