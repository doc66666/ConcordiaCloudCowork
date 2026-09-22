# ConcordiaCloudCowork 项目章程

> 状态：Draft v0.1  
> 适用版本：R0.0–R1.0

## 1. 项目使命

ConcordiaCloudCowork 是一个面向团队的分布式实时协作 Workspace。项目的第一目的不是做出功能最多的办公产品，而是通过一个业务上自然需要实时性、一致性、长连接和故障恢复的场景，形成可验证的 Java 后端工程经验。

一句话目标：

> 用 Java 构建实时协作的连接、路由、可靠日志、恢复与微服务基础设施；用成熟 Yjs 解决浏览器端 CRDT 合并。

## 2. 学习与求职目标

项目完成后，应能基于亲自编写和验证的代码回答：

- Netty 的 EventLoop、Channel、ByteBuf 和背压如何落到真实业务？
- 大量长连接与热点文档的瓶颈为什么是 fan-out，而不只是入口 QPS？
- ACK 在什么时刻发送，进程在不同时间点崩溃会发生什么？
- 如何用幂等键处理客户端重发和 MQ 重复消费？
- 一致性哈希为什么不能独自保证唯一 owner？
- lease、epoch 和 fencing token 如何阻止旧节点继续写？
- snapshot 与 operation log 如何配合恢复？
- Redis、RocketMQ、Elasticsearch 为什么需要，又为什么不进入某些链路？
- 如何为一个微服务系统建立指标、追踪、压测和故障演练？

## 3. 用户与核心场景

主要用户是小型至中型团队成员。R1.0 只保证以下核心场景：

1. 用户注册、登录并管理会话。
2. 用户创建 Workspace、邀请成员并分配角色。
3. Editor 创建并编辑富文本文档，Viewer 只读。
4. 多个用户实时看到内容、光标和在线状态。
5. 用户短暂离线后恢复连接，未确认修改能够重发并最终收敛。
6. 用户添加文本评论并解决评论线程。
7. 系统生成可靠快照并能在协作节点崩溃后恢复。
8. 用户搜索有权访问的文档。
9. 用户上传和引用文件。
10. 用户参加有限资源预约，系统不超卖。

## 4. R1.0 成功标准

### 4.1 功能

- 两个浏览器可持续同时编辑同一文档。
- 离线、乱序、重复发送后内容最终一致。
- Viewer 的写操作被拒绝；权限撤销影响已存在的长连接。
- 搜索、文件和预约形成各自完整但收敛的业务闭环。

### 4.2 可靠性

- 客户端收到 durable ACK 后，重启服务不能丢失该更新。
- “数据库已提交但 ACK 丢失”时，客户端重发不会形成重复效果。
- 任一 collaboration node 崩溃后，新 owner 能从耐久状态恢复。
- stale owner 携带旧 epoch 的写入被最终存储拒绝。
- codec、搜索或 MQ 暂时不可用时，实时编辑仍能运行。

### 4.3 工程证据

- 关键模块具有单元、集成和故障测试。
- 至少三份可复现性能报告。
- 至少两份故障演练/事故复盘。
- 所有简历数字可追溯到脚本、环境和原始结果。
- 新开发者可依据 README 在 30 分钟内启动核心环境。

## 5. 硬性约束

### 5.1 语言边界

- Java 21：REST 服务、网关、实时连接、协作 owner、持久化、消息、搜索、文件、预约和治理。
- TypeScript：浏览器前端，以及唯一的 `collab-codec-service`。
- codec service 只提供算法能力，不负责鉴权、路由、业务事务、ACK 或数据库所有权。

### 5.2 事实源

- 用户、Workspace、权限和文档元数据：PostgreSQL。
- 文档内容耐久事实：已确认的 Yjs operation log + 已验证 snapshot。
- Elasticsearch：可重建搜索投影，不是事实源。
- Redis：缓存或临时协调数据，不是最终事实源。
- RocketMQ：事件传输，不是业务状态数据库。

### 5.3 开发方式

- 项目所有核心实现由项目所有者亲自编写和理解。
- 可以使用官方脚手架、SDK 和示例，但必须能解释每个核心依赖的作用。
- AI 默认只用于解释、评审、测试建议和排查方向；除非明确要求，不直接生成完整业务实现。
- 每次只跨越一个清晰的阶段门，不并行铺开多个大型模块。

## 6. 范围

### 6.1 R0.2 MVP

- Auth、Workspace、Document metadata。
- 基础 Tiptap 编辑器。
- Java WebSocket/Netty 单节点协作。
- Yjs update 传输、operation log、durable ACK、去重和重连。
- 基础 snapshot、评论和权限。
- PostgreSQL、少量 Redis、基础指标。

### 6.2 R1.0

- realtime gateway 与 collaboration node 分离。
- Nacos 服务注册与发现。
- 双 collaboration node、owner lease、epoch 和故障转移。
- RocketMQ + Outbox、搜索、文件和资源预约。
- Prometheus/Grafana/tracing、压测和故障演练。

### 6.3 明确不进入 R1.0

- 自研完整 CRDT/OT。
- 白板、表格公式引擎。
- 跨地域多活。
- 自动 Block 动态分片。
- 生产级 Kubernetes 多集群。
- ShardingSphere 主线改造。
- RAG/Agent。

## 7. 非功能目标

下列数字在完成基线测量前均为验收目标：

| 项目 | R0.2 | R0.3/R1.0 |
|---|---:|---:|
| 空闲 WebSocket | 500 | 2,000+，以本机资源为准 |
| 活跃编辑者 | 20 × 2 updates/s | 100 × 2 updates/s |
| durable ACK P95 | < 150 ms | < 100 ms |
| owner 恢复 | 单节点重启 < 10 s | failover < 5 s |
| 已 ACK 更新丢失 | 0 | 0 |
| 重复存储效果 | 0 | 0 |

性能报告必须同时记录错误率、消息大小、文档大小、编辑/查看比例、JVM 参数、硬件和测试时长。

## 8. 初始技术基线

| 类型 | 选择 |
|---|---|
| Java | Java 21 LTS |
| 构建 | Maven 3.9.x |
| REST | Spring Boot 4.0.x 候选线、Spring MVC、MyBatis、Flyway |
| 微服务 | Spring Cloud 2025.1.x、Spring Cloud Alibaba 2025.1.x 候选线 |
| 实时 | Netty WebSocket |
| 内部通信 | 初期 HTTP；拆分后按场景使用 gRPC/HTTP |
| 注册/配置 | Nacos |
| DB | PostgreSQL 18.6 |
| Cache | Redis；许可敏感环境保留 Valkey profile |
| MQ | RocketMQ 5.x，与 BOM 锁定 |
| Search | Elasticsearch 官方 Java Client |
| Object Storage | S3 API，开发 profile 使用 RustFS |
| Frontend | React、TypeScript、Vite、Tiptap、Yjs |
| Codec | TypeScript + 官方 Yjs，内部服务 |
| Observability | Micrometer、Prometheus、Grafana、OpenTelemetry |

版本号必须作为兼容三元组处理。精确 patch 只在 Phase 0 依据 Spring Cloud Alibaba 官方矩阵，经 BOM、最小启动、Nacos 注册和集成测试后写入版本目录；不得跨矩阵混搭，所有镜像禁止使用 `latest`。

## 9. 服务命名基线

| 服务 | 初次出现 | 职责 |
|---|---|---|
| `core-service` | R0.0 | 初期 identity/workspace/document 模块化单体 |
| `realtime-gateway` | R0.3 | WebSocket 连接、认证、限流、背压和本地 fan-out |
| `collaboration-service` | R0.2/R0.3 | 文档会话、owner、序号、持久化、回放和广播决策 |
| `collab-codec-service` | R0.2 | Yjs merge/compact/materialize/validate |
| `identity-service` | 后期提取 | 身份、令牌与会话 |
| `workspace-service` | 后期提取 | Workspace、成员、邀请、任务/评论初期归属 |
| `document-service` | 后期提取 | 文档元数据、权限、版本与协作控制接口 |
| `search-service` | R0.4 | 搜索索引消费和查询 |
| `file-service` | R0.5 | 文件元数据、预签名和上传状态机 |
| `reservation-service` | R0.6 | 有限资源预约与补偿 |

服务提取顺序由 [微服务演进文档](02-microservice-evolution.md)约束，不能仅因表数量增加就拆服务。

## 10. 决策机制

以下变更必须新增 ADR：

- 改变事实源；
- 新增同步服务依赖；
- 新增编程语言或存储产品；
- 修改 ACK 语义；
- 修改 owner/lease/fencing 模型；
- 拆分或合并服务；
- 改变公共 REST、事件或 WS 协议的兼容规则。

普通字段补充、内部重构和不改变语义的性能优化可通过 issue + PR 说明完成。

## 11. 术语

- **Yjs update**：浏览器 CRDT 产生的二进制增量，不是手写的字符位置操作。
- **operation batch**：Java 为一个或多个 Yjs update 形成的耐久批次。
- **serverSeq**：Java 为每篇文档的耐久批次分配的连续序号。
- **owner**：当前负责某文档写入决策的 collaboration node。
- **collaboration node**：`collaboration-service` 的一个运行实例，不是独立的第二种服务。
- **epoch/fencing token**：随 owner 更替单调增加、用于拒绝旧 owner 的编号。
- **durable ACK**：operation 已完成耐久提交后才返回的确认。
- **snapshot**：截止某个 serverSeq 的可验证 Yjs 状态，用于加快恢复。
- **projection**：由事实数据派生、可重建的普通 JSON/文本/搜索结构。
