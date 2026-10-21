# ConcordiaCloudCowork 分阶段路线图

> 状态：Draft v0.1  
> 计划基准：每周 15–20 小时、核心代码亲自编写、AI 以讲解和评审为主  
> 面试可用核心版预计：6–9 个月

## 1. 路线图原则

1. 每个阶段都产生可运行的纵向闭环，不留下大量只有接口没有实现的服务。
2. 先证明单节点协议正确，再引入分布式；分布式不能修复一个本身不可靠的单节点协议。
3. 先在模块化单体里形成业务边界，再逐个提取微服务。
4. 中间件只在它解决了已经出现的问题时加入。
5. 每阶段必须通过验收门才能开始下一阶段。
6. 学习、实现、测试、故障演练和文档都计入工期。

### 当前检查点：2026-10-21

- 云端业务基线 `aa93985` 的三阶段证据保留在 `backend/testing-cloud-concurrency`，报告提交 `8df63af`；不重写旧提交、不把原始日志批量合入开发分支。可复用工具按文件移植，来源及本轮适配见云端交接文档。
- 已验证 100/100/600、跨节点 32/200/600、500/35/60（连接数/全体更新每秒/秒）；500/50 无有效通过，发压端计算压力明显，后端上限未确定。10 分钟通过不等于长期内存稳定。
- 当前工作为验收收尾：失败后独立 PG 诊断、现有链路的关键阶段计时、测试工具可移植性及文档纠偏；不在本地压测。后续在有保护的云环境复验，再进入聊天/邀请投递闭环；不为压测数字继续拆分架构。
- 仍需真实 Nacos/MQ 全链路、分离发压主机、多文档和内存稳定性验证。旧日期检查点记录当时状态，不覆盖本条。

### 历史检查点：2026-10-20

- 正式接纳文档软亲和＋通知唤醒，并保留共享日志与跨节点兜底；实验路线合入 `backend/development`，不再作为待选方案搁置。默认软亲和/提示启用，fixed/spread/纯轮询作为回退。
- 已实现增量耐久与周期快照分离，以及真实 Core/Nacos ticket 选路、失败入口排除。旧实验验证了减少重复同步工作的价值，不证明新代码的性能；按用户要求本轮不编译、不运行测试或基础设施。
- 下一步是在新测试环境验证迁移、恢复与真实选路，然后进行同版本长测。当前架构以 [总体架构](03-architecture.md) 为准，下方严格单主和历史服务图不再作为必须实现的步骤。

### 历史检查点：2026-10-18

- 已补协作服务运行监控：本机连接/水位积压/线程池、追加与归档计量、共享恢复/清理任务低频采样，以及独立本机端口的 Prometheus 指标与 Netty 就绪检查。没有改正文协议或增加每次编辑的 SQL；尚未部署 Prometheus/Grafana/告警通知，指标不等于压测完成。启动方式和聚合边界见 collaboration-service README。

- 已补有限文档恢复和用户体验保护：共享 PG 恢复任务、缺口限次检查、隔离旧日志后回退可靠快照、新恢复标识防旧增量重放；前端支持已打开文档的断线草稿、限次重连、恢复草稿查看/导出。统一 HTTP 超时且不自动重放修改。ChatService 通知保留任务 TODO；浏览器征集恢复、任意损坏自动修复与离线冷启动未实现。部署需同时更新全部协作节点与前端。

- 已完成正文协作 MVP：Redis Streams 多节点独立游标分发、快照补同步、连续序号与应用确认、独立 PostgreSQL 异步归档/恢复，以及 TypeScript Yjs 校验合并服务。正常实时更新不经过 SQL。
- 前端已接入最小 Y.Text 编辑器与 IndexedDB 待发送日志；Redis 接收回执不是最终保存确认，归档水位覆盖后才移除本地记录。
- 成员移除/角色变更的 Outbox → RocketMQ → 各节点 Channel 失效链路已经实现。不要把下方历史学习检查点里的“尚未实现”当成当前状态。
- 已补可重复的性能基线，并据此优化有界分发追赶与归档重访；进一步提供独立 JVM 的四文档/节点强制退出/换节点重连/幂等重放/重启恢复演练。测试仍在单机且身份为受控替身，不等于生产容量或存储高可用。启动方式和实际边界集中在 collaboration-service README。
- 文件树删除已接通正文生命周期：同事务写入 DOCUMENT_DELETED Outbox，MQ 通知各节点，Redis 原子禁写并清理日志，关闭连接，独立 PG 持久化清理任务并分批删除正文；保留最小删除标记以防旧请求恢复文档。HTTP 成功不代表异步清理已经完成。
- 已接通跨节点 Presence、Yjs 相对光标/选区同步、应用层心跳及断线/租约清理。前端提供最小在线连接与位置展示；不增加 SQL 表，不把光标状态放入可靠消息日志，未做编辑器内彩色光标覆盖层。
- 当前不是生产完成版：尚缺系统性压测、高可用部署、容量/历史保留治理、聊天邀请卡片、附件对象存储，以及编辑器交互完善等产品能力。
- 下方发布里程碑和服务拓扑是最初规划，实际开发已提前实现其中部分跨节点及可靠持久化能力；以当前代码和服务 README 为准，不按历史月份估算进度。

### 历史检查点：2026-10-06

- 已具备：注册/登录与 JWT/Refresh Session、空间/成员/邀请管理、文件树创建/查询/重命名/移动/受限批量物理删除，以及最小前端工作台。
- 10-04 已补齐：文件树删除闭环、React 工作台、独立 Java collaboration-service、Netty 生命周期、短期票据与 Redis GETDEL、升级前鉴权、Channel 身份绑定及诊断连接。
- 10-05 已补齐：JSON 控制帧、HELLO/JOIN、独立服务凭据保护的 core 内部权限接口、有界 worker HTTP 验权、单 JVM 文档会话、PING/PONG、LEAVE/断线清理、重复 JOIN、JOIN 超时及晚到 RPC 防僵尸连接。前端握手后自动 JOIN，确认后才启用诊断操作。此步由用户明确交给助手实现。
- 后续已补齐：共享 Redis 基础数据查询缓存、Nacos 注册发现及 OpenFeign 内部权限调用；identity 暂不独立部署。
- 10-06 已补齐：权限 Outbox 表（V005）、普通实体/枚举/Mapper，成员移除与角色变更在原业务事务内记录事件。Service 已支持一条 SQL 批量领取并直接返回更新后的 List，包含到期筛选、过期接管和 SKIP LOCKED；定时投递器已接入有上限的工作线程池、空闲名额控制、成功确认和失败后延迟重领。参数集中在 YAML，当前启动时读取，Nacos Config 热更新尚未接入。最新调度/确认/重试改动按用户要求未运行测试。
- MQ 入门环境已补齐：WSL Docker RocketMQ 5.5.0（NameServer + Broker/Proxy）、官方 Java SDK 5.2.2、可选 `mq-dev` Producer 配置。用户编写的 PermissionOutboxPublisher 已完成六字段业务 JSON、Tag/Key 与回执返回；独立学习 Topic 已验证实际 Publisher 发送、接收及 ACK，定向 7 项测试通过（含禁用时不要求 MQ Bean、配置注入和异常原因保留）。collaboration 已补 mq-learning profile、PushConsumer Bean、用户编写的解析 Listener 和两个稳定实例学习消费组；本步编译检查通过，未运行消费测试。实际撤权、版本处理、JOIN 竞态和 Channel 失效尚未实现，不能视为业务闭环。
- 验证：10-06 core Maven test 237 项全部通过，无跳过，包含真实 PostgreSQL/Redis/RocketMQ、Outbox 事务回滚与并发幂等、隔离测试库中的批量领取/并发跳锁/新值返回测试；本机数据库仍为 V005。此前 collaboration 35 项通过，含真实 Redis/Nacos 与 Feign 双实例验证；前端此前 20 项测试与生产构建通过。本次未重跑未修改的 collaboration/前端，也未做页面联调或重新打包。
- 尚未完成：正文/Yjs 多人编辑、持续权限撤销、操作日志/快照/断线恢复、多节点路由与故障转移、MQ 可靠事件和系统性压测。JOIN_ACCEPTED 的 contentSyncReady=false；会话接入不等于正文进入 LIVE，也不是生产就绪的协作服务。
- 所处位置：控制面基础和实时接入已有可运行闭环，正在进入 R0.1；不是 R0.1 已完成，更不能据此认定整个分布式协作项目已过半。上述历史工期仅为规划基线，不是剩余工期承诺。
- 后续协作：先讲清需求、输入输出、字段、异常与验收；助手补依赖/配置/DTO/VO/骨架，用户实现事先约定的核心方法，完成后再评审测试。不得因用户说“继续”便代写全部核心逻辑；用户明确交给助手实现的除外。页面联调按用户明确要求再安排。

## 2. 发布里程碑总览

| 版本 | 结果 | 预计累计工时 | 建议日历 |
|---|---|---:|---:|
| R0.0 | 工程骨架与控制面基础 | 60–90h | 第 1–1.5 个月 |
| R0.1 | 单节点双人实时编辑 | 160–230h | 第 2–3 个月 |
| R0.2 | 可靠持久化、重连和快照 | 260–370h | 第 3–4.5 个月 |
| R0.3 | 网关拆分、双节点与故障转移 | 370–520h | 第 5–6.5 个月 |
| R0.4 | 可靠事件和搜索 | 440–610h | 第 6–7.5 个月 |
| R0.5 | 文件、监控与性能基线 | 520–720h | 第 7–9 个月 |
| R1.0 | 预约、收尾与面试材料 | 650–900h | 第 9–12 个月，可按求职时间裁剪 |

若求职时间紧，R0.4 加上完整压测和故障报告即可形成第一版简历项目；文件和预约可以后续补充。

## 3. 服务拓扑演进

### R0.0

```text
web
  ↓ HTTP
core-service
  ├─> PostgreSQL（用户/凭据/refresh session 事实）
  └─> Redis（注册/登录限流和临时状态）
```

此时没有 MQ、ES、专用网关或微服务拆分。Nacos 完成注册兼容性验证；Redis 从 Identity 开始承担有 TTL 的入口限流，但不保存 token 或账号事实。

### R0.1

```text
web ──HTTP──> core-service ──> PostgreSQL
  └─WebSocket──> collaboration-service（单节点，连接层暂时同进程）
```

Yjs 只在浏览器。第一版可以先只内存协作，再尽快进入 R0.2。

### R0.2

```text
web ──HTTP──> core-service
  └─WS──> collaboration-service ──> PostgreSQL operation log
                        └─async──> collab-codec-service
Redis：WS ticket、有限缓存
```

仍可使用固定地址/Compose DNS；即使本地已有 Nacos 容器，也不让业务正确性依赖它。

### R0.3

```text
API Gateway ──> core-service
Realtime Gateway × 2 ──> Collaboration Service × 2
                              └─> Codec Service × N
Nacos：注册、发现、配置
PostgreSQL：事实源与 fencing
Redis：缓存与临时状态
```

### R0.4+

```text
业务写入 + outbox
        ↓
RocketMQ
  ├─ Search Service → Elasticsearch
  ├─ Notification consumer
  └─ Audit/Analytics consumer
```

之后再逐步提取 identity/workspace/document，以及增加 file/reservation。

## 4. Phase 0：环境与工程基线

### 目标

建立一套可以长期维护的开发环境和仓库规则，不实现复杂业务。

### 任务

- 安装并固定 JDK 21；Maven 使用 toolchains，而不是依赖当前系统默认 JDK。
- 对 Spring Boot / Spring Cloud / Spring Cloud Alibaba 候选三元组做最小兼容性 spike；以官方矩阵和实际测试锁定，不跨矩阵混搭。
- 在 WSL2 中安装 Docker Engine + Compose plugin；若未来需要 GUI，也可改用 Docker Desktop。两种方式只保留一个实际 daemon，确认 Linux container 可运行。
- 初始化 Git、Maven parent、Web 和 codec 目录。
- 配置 compiler release 21、格式化、测试、覆盖率基线。
- 建立 `.env.example`，禁止秘密入库。
- 建立文档目录、ADR 模板、issue 模板。
- Compose 默认只启动 PostgreSQL，并提供按需启动的 Nacos profile；Java 应用在 Windows IDEA 中调试，不放入日常开发 Compose。
- CI 完成 compile、unit test、format check。

### 产物

- 空项目可构建。
- PostgreSQL 可启动并通过 health check。
- README 包含环境验证步骤。
- ADR-0001：语言与 Yjs 边界。
- ADR-0002：模块化单体优先。

### 阶段门

- 新 clone 能按文档完成构建。
- `mvn test` 使用 JDK 21。
- 没有未锁定的核心依赖和 `latest` 镜像。

## 5. Phase 1：控制面模块化单体（R0.0）

### 学习重点

Spring Boot、HTTP、Spring Security、MyBatis、PostgreSQL 索引与事务、Flyway、Redis Lua/TTL、Testcontainers。

### 模块顺序

#### 1. Identity

- user、credential、refresh session 表。
- 注册、登录、access token、refresh rotation、logout。
- JWKS 和 resource server 校验。
- 第一次登录闭环即使用 RS256 access JWT，不做临时 session token。
- Redis 注册/登录限流、PostgreSQL 持久账号锁定和 refresh reuse detection。

#### 2. Workspace

- workspace、member、invitation 表。
- Owner/Admin/Editor/Viewer 权限矩阵。
- 创建 Workspace、邀请、接受邀请、角色变更、移除成员。
- 跨 Workspace 越权测试。

#### 3. Document metadata

- document 元数据，不存富文本正文。
- 创建、查询、列表、重命名、移动、删除。2026-10-04 决策：文件树节点采用物理删除，不实现无恢复入口的归档；Workspace 归档保持不变。
- cursor pagination。
- Workspace 权限继承和文档级覆盖的接口占位。

#### 4. 最小 Web

- 登录页。
- Workspace 列表/成员页。
- 文档列表和空编辑页。
- 不进行复杂设计系统开发。

### 阶段门

- 所有 DDL 由 Flyway 从空库执行。
- 越权、重复邮箱、重复邀请和 refresh 重放有自动测试。
- OpenAPI v0.1 中 Phase 1 接口已实现并保持兼容。
- 仍然只有一个 `core-service` 部署单元。

## 6. Phase 2：协同编辑概念验证（R0.1 前半）

### 目标

先理解 Yjs 和协作数据流，不立即实现分布式架构。

### 顺序

1. 在浏览器本地创建 `Y.Doc`，观察 update bytes。
2. 两个浏览器通过最简单的开发 provider 互通，理解 awareness 和 update。
3. 给 Tiptap 顶层节点增加稳定 block ID。
4. 使用 y-indexeddb 验证刷新后本地状态恢复。
5. 写一份实验报告：Yjs update、state vector、awareness 分别是什么。
6. 删除或隔离临时 provider，开始自有 Java 协议。

### 阶段门

- 能亲自解释同一 update 重复应用为什么不重复产生内容。
- 能解释 awareness 为什么不能当正文持久化。
- 能展示离线修改在重新连接后收敛。

## 7. Phase 3：Java 单节点实时协作（R0.1）

### 学习重点

Netty pipeline、EventLoop、Channel 生命周期、WebSocket、ByteBuf、线程切换和背压。

### 顺序

1. Java Netty 服务完成握手、PING/PONG 和安全关闭。
2. HTTPS 接口签发单次 WS ticket。
3. 定义 `HELLO/JOIN/LEAVE/UPDATE/ACK/ERROR` 协议；ticket 在 HTTP 101 前消费，不再维护第二套连接内 `AUTH`。
4. 实现 `DocumentSession` 和连接状态机。
5. 接收并广播 opaque Yjs update。
6. 添加 Viewer/Editor 检查。
7. 添加帧大小、更新速率和 outbound queue 限制。
8. 添加连接数、入站/出站字节、慢客户端指标。
9. Playwright 启动两个浏览器完成 E2E。

### 暂不做

- Nacos。
- 两个实时节点。
- RocketMQ。
- server-side Yjs materialize。
- Elasticsearch。

### 阶段门

- 连续双人编辑 30 分钟不分叉。
- Viewer 构造 UPDATE 帧会被拒绝。
- 慢消费者达到硬阈值后被断开或要求 resync。
- Netty EventLoop 上没有 JDBC 或阻塞 RPC。

## 8. Phase 4：可靠日志、ACK 和恢复（R0.2）

### 顺序

1. 创建 stream head、operation batch、snapshot 表。
2. 引入 `(documentId, clientInstanceId, clientSeq)` 幂等键。
3. 持久化完成后才发送 ACK。
4. 实现 JOIN high watermark、catch-up 和 `RESYNC_REQUIRED`。
5. 客户端 pending update 只在 durable ACK 后删除。
6. 新建 `collab-codec-service`，先提供 merge/materialize。
7. snapshot job 异步调用 codec，不阻塞实时热路径。
8. 实现 snapshot 校验、pointer CAS 和旧日志清理策略。
9. 评论使用 Y.RelativePosition。
10. 完成 crash-window 故障矩阵。

### 必做故障

- 数据库提交前 kill。
- 提交后、ACK 前 kill。
- ACK 到达后客户端立即断网。
- snapshot worker 中途退出。
- codec service 停机和恢复。
- 日志重复、乱序和 checksum 错误。

### 阶段门

- 已 ACK 更新重启后零丢失。
- 相同 client operation 重发不产生第二条业务效果。
- codec service 停机时编辑不受影响，只有 snapshot/projection 积压。
- 任一文档可从 snapshot + 后续日志恢复。

## 9. Phase 5：Nacos、网关拆分与双节点（R0.3）

### 顺序

1. 把 Phase 0 已验证的 Nacos 正式纳入运行链路，让现有 Java/TypeScript 服务直接注册。
2. 建兼容性测试：注册、心跳、注销、Nacos 重启自动恢复。
3. 从 collaboration service 提取 `realtime-gateway`。
4. 定义 gateway ↔ collaboration 的内部协议。
5. 两个 gateway 实例，本地 fan-out。
6. 两个 collaboration 实例，先手工分配不同文档。
7. 加 rendezvous hashing 作为 owner 候选选择。
8. PostgreSQL lease + epoch + fencing 成为最终写入保护。
9. route cache、NOT_OWNER 刷新和 graceful drain。
10. 网络分区、GC pause 和旧 owner 复活测试。

### 阶段门

- 任何时刻同一文档只有一个 epoch 可成功落库。
- kill owner 后客户端自动恢复或明确 resync，不出现静默丢失。
- kill gateway 只导致它承载的连接重连。
- TypeScript codec 直接注册 Nacos，无无意义 Java 转发服务。

## 10. Phase 6：可靠事件与搜索（R0.4）

### 顺序

1. 加 `outbox_event`，业务事务与事件同事务提交。
2. 引入 RocketMQ 和 relay。
3. 定义事件 envelope、schema version 和消费者幂等表。
4. codec materialize 输出普通文本/JSON projection。
5. `search-service` 消费 projection 事件写 ES。
6. 查询接口实施权限过滤。
7. 加 aggregateVersion，防止旧事件覆盖新投影。
8. 完成全量 reindex 与 alias 切换。
9. 停 consumer 制造积压并测量追平。

### 阶段门

- ES/RocketMQ 故障不影响文档编辑。
- 重复、乱序消息不会回退索引版本。
- 删除 ES 索引后可以从事实源完整重建。

## 11. Phase 7：文件、监控和性能基线（R0.5）

### 文件顺序

1. 定义 `ObjectStoragePort`。
2. S3 兼容本地 profile。
3. 预签名直传。
4. multipart upload 状态机。
5. 中断续传、hash、租户内去重和垃圾清理。

### 可观测顺序

1. Micrometer 指标命名和 cardinality 审核。
2. Prometheus + Grafana。
3. OpenTelemetry trace。
4. WebSocket 自定义 context 传播。
5. Dashboard 和基础告警。

### 性能顺序

1. idle connection。
2. 多文档活跃编辑。
3. 单热点文档 fan-out。
4. 慢客户端。
5. owner 恢复。
6. MQ 积压恢复。

### 阶段门

- 每个性能结论可由仓库脚本复现。
- 记录一次发现瓶颈、定位和优化前后对比。
- 1 GB 文件中断后可续传，业务 Java 堆不随文件大小线性增长。

## 12. Phase 8：微服务逐个提取

提取顺序以 [微服务演进文档](02-microservice-evolution.md)为准。默认顺序：

1. `realtime-gateway`（在 R0.3 已完成）。
2. `search-service`（天然异步投影）。
3. `file-service`（独立存储边界）。
4. `identity-service`（安全边界清晰后）。
5. `document-service`。
6. `workspace-service`。
7. `reservation-service`（作为新业务直接独立）。

每次只提取一个服务，完成契约测试、数据迁移和回滚演练后再进行下一次。

## 13. Phase 9：预约与 R1.0 收尾

### 预约

- Idempotency-Key。
- Sentinel 活动维度限流。
- Redis Lua 去重、预扣和 hold。
- RocketMQ 异步落库。
- 唯一索引和消费幂等。
- 延迟过期、补偿和定时对账。
- 10,000 请求竞争 100 库存的可复现测试。

### 收尾

- 安全检查、SBOM 和依赖扫描。
- Compose 分层 profiles。
- runbook、架构图、ADR 和事故复盘。
- 5–8 分钟演示视频。
- 简历 bullet 与报告链接。

## 14. 前六周建议节奏

### 第 1 周

环境、仓库、Maven parent、PostgreSQL、CI、ADR。

### 第 2 周

user/credential/refresh session、注册登录、JWT/JWKS。

### 第 3 周

Workspace/member/invitation、角色矩阵和越权测试。

### 第 4 周

Document metadata、分页、归档、最小前端页面。

### 第 5 周

React/TypeScript 必要知识、Tiptap 单机编辑。

### 第 6 周

Yjs 本地实验、awareness、IndexedDB 和双浏览器 PoC。

若任一周的自动测试和复盘没有完成，不把未完成项隐藏到“技术债”后直接前进。

## 15. 每周计划模板

每周最多安排：

- 一个主功能目标；
- 一个基础知识主题；
- 一个自动化测试目标；
- 一个文档/复盘目标。

周末复盘回答：

1. 本周新增了什么可演示行为？
2. 哪个不变量已经由测试保护？
3. 哪个问题最耗时，根因是什么？
4. 下周是否满足阶段前置条件？
5. 有没有引入没有实际解决问题的组件？
