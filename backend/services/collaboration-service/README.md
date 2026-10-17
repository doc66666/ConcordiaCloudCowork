# collaboration-service

独立的 Java 21 Spring Boot 应用，继承仓库根目录父 POM，与 `core-service` 分别启动、分别打包。不依赖 core-service 的 JAR，也不扫描它的包。

## 当前骨架

- Spring MVC：HTTP 管理入口，默认 `127.0.0.1:8081`，避免与 core 的 8080 冲突。
- Actuator：仅公开 `/actuator/health`，不显示内部详情。
- Validation：供后续消息/配置校验使用。
- Netty transport、codec-http、handler：为后续自定义 WebSocket 服务准备，版本由继承的 Spring Boot BOM 管理。
- Spring Boot Test：启动真实随机端口 HTTP 服务，验证无数据源也能启动、健康检查返回 UP。

**8081 是 HTTP 管理端口；启用 `realtime-dev` profile 后，Netty 另行监听 `127.0.0.1:8082/realtime`。** ticket 鉴权、HELLO/JOIN、权限复核、PING/PONG 和 LEAVE 可独立使用；再加 `content` profile 启用 Yjs 正文同步及后台归档。开发监听只绑定本机，不直接暴露公网。

`RealtimeServer` 管理监听 Channel、acceptGroup 和 ioGroup。正常退出和绑定端口失败都会释放资源。每个浏览器连接创建自己的 pipeline/handler；DocumentSessionService 是 Spring 单例，所有连接共享它管理的文档会话集合。

## 正文协作闭环（2026-10-17）

正文实时链路采用独立 Redis Streams，后台定期批量归档至独立 PostgreSQL 实例。
当前已完成二进制消息接收/校验、key 工具、`redis/append-document-update.lua` 和 Java 日志 Service 的脚本调用。
Java 调用保持 payload 原始二进制，文本参数使用 UTF-8；脚本结果转换为单个追加结果 DTO，冲突/存储异常抛业务错误。
`app.document-log.enabled` 默认关闭，正文日志连接使用独立配置，不替换票据 Redis。
Netty 写入、跨节点读取/投递、快照补同步、浏览器应用确认和后台归档已接通。`UPDATE_RECEIVED` 仅表示进入 Redis；`PROGRESS.archivedSeq` 是 PostgreSQL 已提交的连续水位，客户端收到后才能删除对应 IndexedDB 待发送记录。

分发准备层已提供 `readAfter(documentId, afterServerSeq, batchSize)`、`ServerUpdateDto`、服务端二进制编码及 EventLoop 单连接派送。
`readAfter` 使用独立游标的 XREAD（当前非阻塞、单批最多 8 条），只读取已登记到 head 的连续更新；历史缺口返回 RESYNC_REQUIRED，不能直接跳到最新编号。
`DocumentRealtimeServiceImpl` 每个节点独立轮询自己有人在线的文档，默认 100ms；同一文档同时只有一轮。首次 JOIN 的 `contentSyncReady=false`，收到快照及后续增量并回报 APPLIED 后才发送 `SYNC_READY`，此时允许编辑。
单批按 serverSeq 顺序逐条广播，每条内部向本机连接并行派送；上一条完成后才启动下一条，编码在独立工作线程执行。空批返回原游标，任一条失败则后续条目不再发送，整轮异常结束。
`DocumentUpdateSyncService.syncOnce` 使用独立工作线程读取，并限制本实例同文档一轮在途及总在途批次数；它不保存节点游标，只在本轮全成功时返回可推进到的编号。
读取循环保存成功游标后才开始下一轮，失败保留旧游标并退避。新加入者从 PG 快照水位加入，必要时回退本机读取游标；已有连接按 lastSent 跳过重复更新。Redis 已裁剪的历史从独立 PG 原始更新表补读；实时正常读取不访问 SQL。
客户端 APPLIED 与节点发送游标分开。即使最后一条更新没有应用成功，定期 PROGRESS/APPLIED 和服务端 15 秒进度停滞检查也会要求重连。首次补同步 30 秒超时；慢连接关闭后重新补齐，不无限堆积内存。
浏览器来源连接也接收自身更新，以便统一维护连续 serverSeq；Yjs provider 必须标记远端应用 origin，避免收到后再次发送。

追加脚本使用同 slot 的 `updates` Stream、`head` String、`dedup` Hash 和 `generation` String；另有后台归档提交水位 `archived`。
`head` 必须先初始化：新文档为 `0`；历史文档须由恢复流程根据已归档水位初始化 `head` 和 Stream 的最后生成 ID。
缺失初始化或非零 head 对应的 Stream 消失时返回 `RECOVERY_REQUIRED`，不从 1 重新分配编号。
Stream ID 使用 `serverSeq-0`，编号保持 signed-long 范围内的十进制字符串，避免 Lua 浮点精度损失。

正常追加先 `XADD`，再 `HSET` 登记去重信息，最后 `SET` 推进 head。
Lua 不提供失败回滚；发生末尾更新已写入、元数据未完成的情况时，下一次调用先读取并修复该末记录，未修复成功前不追加新更新。
不在追加时设置 TTL 或 MAXLEN；旧日志只能在归档提交后由独立流程清理。
调用参数/类型异常、日志元数据损坏或存储写入失败均不能返回成功。
`APPENDED`、`DUPLICATE` 返回 UPDATE_RECEIVED。归档每批最多 8 条，后台事务把原始增量、完整 Yjs 快照、归档水位一起提交，然后公布 Redis archived 水位。多实例通过 PG 文档行锁和 SKIP LOCKED 避免重复归档。

Redis 仅保留最近至少 128 条已归档更新，未归档内容不裁剪；幂等身份继续保留。PG 原始更新当前不自动删除。head 缺失时，在 PG 文档行锁下重建最近日志和完整去重记录，最后发布新的 generation/head；旧连接代次失效。只丢一部分 Redis key、或恢复了比 PG 更旧的 Redis 备份时采取失败关闭，不擅自覆盖在线数据。

### 启动

WSL 终端保持打开（本机 WSL 无前台进程时可能自动停止）。Windows PowerShell 输入 `wsl -d FedoraLinux-43 -u root`，然后在 WSL 中运行：

```bash
systemctl start docker
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose --profile content up -d --build --wait document-redis document-postgres yjs-codec
```

新增独立服务：Redis `localhost:16380`；PG `localhost:15433/collaboration`，用户 `collab_app`，密码 `123456`；TS codec `localhost:18090`。PG 启动应用时建立 `collaboration.document_state` 和 `collaboration.document_update`，不访问 Core 的 PG 实例。

IDEA 中 collaboration 的 Active profiles 使用 `local,realtime-dev,content`。A 使用 HTTP/WS `8081/8082`，B 使用 `COLLAB_HTTP_PORT=8083;REALTIME_PORT=8084`。两者使用相同 DOCUMENT_LOG_SCOPE（默认 local）。现有 Core ticket 签发地址决定浏览器连接哪个节点；部署负载均衡入口另行配置，不通过前端修改票据身份。

前端 `frontend/web` 执行 `npm ci`、`npm run dev`。最小文本编辑器使用 Y.Text("content")，逐步同步。连接失败后点击重新连接，重新申请票据；未归档更新在 IndexedDB 中按用户和文档隔离，重连或刷新时重发，其他用户不会读入这些更新。不存储 ticket/access token。

### 当前边界

- TS codec 有固定隔离工作线程和有界队列，每次更新在进入 Redis 前校验 Yjs 格式；后台用 mergeUpdates 生成完整 CRDT 快照，保留尚未满足的依赖。这增加一次内部 HTTP 调用，后续应实测吞吐再优化，不能声称已达到高并发性能目标。
- 单条更新最多 1 MiB，快照/客户端待发送总量各 8 MiB。达到限制时失败并保留待发送记录，可导出当前文本；尚未做超大文档分片、快照 GC 和生产级容量管理。
- Redis 配置 AOF always、noeviction；最终保存确认以 PG 提交为准。Redis/PG 仍是单实例开发部署，不等于多副本高可用，也不能承诺所有副本和浏览器同时丢失时零数据损失。
- 每次重连重新加载完整快照并追赶；暂未使用 Yjs state-vector 差量快照。未做富文本编辑器、协作者光标/Presence、美化、文件附件和对象存储。
- 归档轮询参数来自配置文件，当前没有 Nacos Config 动态刷新。

### 测试

单元和原有回归：在服务目录执行 `mvn test`。真实存储集成需先启动上述三个容器，再设置 `COLLAB_CONTENT_IT=true`、`COLLAB_LOG_TEST_REDIS_ADDRESS=redis://localhost:16380`、`COLLAB_LOG_TEST_REDIS_PASSWORD=123456` 执行 `mvn test`。集成测试使用随机 scope，清理仅作用于该 scope；不运行 FLUSHDB，不删除 Docker volume。

`DocumentContentClusterTest` 启动两个真实 Netty 实例，连接真实 Redis、PG 和 TS codec，Core 权限使用受控替身；另检查 Spring 正文配置和定时归档。前端 `npm test` 覆盖待发送日志、重连、重复与缺口处理；codec 目录 `npm test` 验证合并并保留乱序依赖。这些不等于生产压力测试。

2026-10-17 验证记录：后端完整回归 86 项中 77 通过、9 项旧环境集成测试按开关跳过；随后补充的水位竞态回归和 7 项正文集成测试均通过。前端 24 项通过，codec 合并/校验测试通过，Java/前端/TS 编译通过。没有进行页面手工联调或容量压测。

已引入 Spring Data Redis、Nacos Discovery、OpenFeign、LoadBalancer、RocketMQ 官方 Java SDK 5.2.2，以及独立归档使用的 JDBC/Hikari/PostgreSQL。`local` profile 的票据 Redis 仍为 localhost:16379，Nacos 为 localhost:18848；正文存储不替换它。JOIN 通过 Feign 查询 Core 的权限接口，不依赖 Core JAR、不直接读其数据库。默认不启用正文数据源；`content` profile 才创建独立 PG/Redis 连接。

## MQ 消费端第一步：接收和解析（2026-10-06）

`RocketMqConsumerConfig` 在 `app.rocketmq.enabled=true` 时创建 SDK 工厂、连接配置、用户编写的 PermissionEventListener，以及 PushConsumer。消费者订阅后，SDK 消费线程调用 Listener.consume；返回 SUCCESS/FAILURE 交由 SDK 确认消费结果，应用退出时调用 close。当前只解析并记录日志，没有使 Channel 失效，所以配置限定 `ccw-mq-learning`，不允许订阅真实 `permission-events` 并提前确认业务消息。接入真实撤权后再移除此阶段限制。

先在 WSL root 中创建学习资源：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose --profile mq up -d --wait --wait-timeout 120 mq-namesrv mq-broker
bash rocketmq/init-topics.sh
```

脚本建立本阶段两个独立消费组，和已有 SDK 收发测试使用的 `ccw-mq-learning-consumer` 分开：

| IDEA 实例 | Active profiles | 环境变量 | 自动形成的消费组 |
|---|---|---|---|
| A | `mq-learning` | `COLLAB_INSTANCE_ID=node-a;COLLAB_HTTP_PORT=8081` | `ccw-mq-learning-collab-node-a` |
| B | `mq-learning` | `COLLAB_INSTANCE_ID=node-b;COLLAB_HTTP_PORT=8083` | `ccw-mq-learning-collab-node-b` |

这里不启用 Netty，先学习消息入口。一起学习实时连接时使用 `local,realtime-dev,mq-learning`，A 加 `REALTIME_PORT=8082`，B 加 `REALTIME_PORT=8084`，并启动相应 Redis/Nacos/core 服务。`COLLAB_INSTANCE_ID` 必须显式填写，重启复用原值；两个并存实例不能共用它，否则形成同一消费组、分担消息，无法各自独立获知变更。固定实例阶段只建立这两个组，后续扩缩容再设计消费组生命周期。

本阶段配置位于 `application-mq-learning.properties`：

| 配置 | 当前值/作用 |
|---|---|
| `app.rocketmq.endpoints` | `ROCKETMQ_ENDPOINTS`，默认 `127.0.0.1:18081` |
| `app.rocketmq.topic` | `ccw-mq-learning`，固定学习 Topic |
| `app.rocketmq.consumer-group` | 按显式 COLLAB_INSTANCE_ID 形成的稳定实例消费组 |
| `app.rocketmq.consumer-thread-count` | `ROCKETMQ_CONSUMER_THREADS`，默认每实例 2 个消费线程 |
| `app.rocketmq.invalidation-timeout-ms` | `PERMISSION_INVALIDATION_TIMEOUT_MS`，默认 3000 毫秒；供 Listener 限时等待本机失效任务，与 SDK 网络超时不同 |
| `app.rocketmq.tls-enabled` | false，仅本机学习环境 |

SDK 过滤 Tag `WORKSPACE_MEMBER_REMOVED || WORKSPACE_MEMBER_ROLE_CHANGED`，不接收学习 Topic 上的普通 Hello 文本。配置只在启动时读取，未接入 Nacos Config 热更新。真正跨机器时应使用所有节点都可达的 MQ Proxy 地址；本机地址只适用于当前 WSL + Windows 多进程。

此步只完成配置、组初始化与编译检查，按用户要求未运行消费测试、未启动两个 Java 实例验证，也没有发送真实业务事件。现有 Publisher 默认发 `permission-events`；本阶段接收入口不会自动收到它。若后续进行学习实验，应只向 `ccw-mq-learning` 发布独立构造的测试事件，不要把真实 Outbox 调度器切到学习 Topic。

本机 `ConnectionRegistryService` 已按“空间 + 用户 → ChannelId → Channel”建立索引；RealtimeTextHandler 握手成功后注册连接，在 channelInactive 时移除这一条连接，即使未完成 JOIN 也清理。用户编写的 revokeAccess(ctx) 已提供 EventLoop 内的单连接失效入口，复用 ERROR、closing、会话移除、Close 帧和一秒兜底断开。最新生命周期改动仅编译检查，未运行测试。

下一步将 MQ 事件交给本机匹配连接，按权限版本判断，在 EventLoop 执行 revokeAccess，并处理 JOIN 竞态。Listener 尚未调用这些关闭动作；正式 Listener 必须等本机必要失效处理完成后才能返回 SUCCESS，不能投递到 EventLoop 后立即确认。学习 Topic 限制仍保留。

## 在 IDEA 运行

1. 在 Maven 工具窗口重新加载仓库根 `pom.xml`，确认两个服务都出现在列表中。
2. 项目 SDK 与 Maven Runner 使用 JDK 21。
3. 直接运行 `com.concordia.cloudcowork.collaborationservice.CollaborationServiceApplication`。无需 local profile，无需先启动 Docker。
4. 访问 `http://127.0.0.1:8081/actuator/health`，应返回 `{"status":"UP"}`。

学习文档会话时，在 IDEA 的 Active profiles 填 `local,realtime-dev`，先启动 WSL PostgreSQL/Redis/Nacos 和 core-service（local）。前端打开文档后点击“建立实时连接”，握手后自动发送 JOIN，只有收到 JOIN_ACCEPTED 才能发送测试 PING。直接连接不带 ticket 的 URL 会被拒绝。环境变量 `REALTIME_PORT` 可修改 Netty 端口，同时要修改 core 的 `REALTIME_PUBLIC_URL`；它与 HTTP 管理端口独立。

握手流程：HTTP 解码 → 聚合完整请求 → WsTicketHandshakeHandler → WebSocketServerProtocolHandler → RealtimeTextHandler。验票成功前不会发送 HTTP 101；票据消费使用 GETDEL，校验通过后直接放进 Channel 的 IDENTITY 属性。失败不回填票据；重试必须申请新票据。

Origin 必须与白名单完全一致，默认允许 `http://127.0.0.1:5173` 和 `http://localhost:5173`；可用 `REALTIME_ALLOWED_ORIGINS` 逗号分隔覆盖，不支持通配符。非浏览器测试也要提供 Origin。该检查不能代替票据认证。路径精确为 `/realtime`，query 只允许一个 ticket。非法/过期/重复票据返回 401，非法来源 403，错误路径 404，Redis 故障 503，均关闭连接。

同步 Redis 查询与 JOIN 内部 HTTP 验权在独立 authWorkers 执行（4 线程，每个执行器队列上限 64），不阻塞 I/O 线程；队列满拒绝，不匿名降级。握手成功后移除验票处理器与握手读超时，消息解析/注册/断线清理在该连接的 EventLoop 执行。应用级定时心跳、连接数/帧频率限制、持续撤权和生产级背压尚未实现。`StringRedisTemplate` 由 Spring Boot 自动配置，不需要 Redisson 锁。

## JOIN 实现与边界（2026-10-05）

1. 升级成功发送 HELLO；客户端必须在 5 秒内**完成** JOIN。错误消息和正在验权都不重置计时。
2. 客户端发送 JSON：`{v:"0.1",type:"JOIN",requestId:"UUID",data:{documentId:"10",clientInstanceId:"票据中的UUID",lastSeenServerSeq:"0",schemaVersion:1}}`。
3. Handler 从 TextWebSocketFrame.text() 取 JSON；RealtimeMessageCodec 检查信封，只把 data 转成 JoinDocumentDto。ID/序号必须是字符串，不接受隐式数字转换。控制消息最多 32 KiB、嵌套 16 层、128 个字段；拒绝重复 key、尾随 JSON 和非法字段类型，允许未知可选字段。
4. DocumentSessionService 检查文档/客户端实例与 Channel 身份一致。userId、workspaceId 来自服务端票据，角色来自 core 的权限查询（现已采用 Redis 基础数据缓存，不保证与 DB 零延迟一致）。
5. worker 调用 `GET /internal/v1/documents/{documentId}/access?userId=...&workspaceId=...`。core 查询 DOCUMENT、明确空间、ACTIVE 用户/空间/成员及有效角色；不存在/无权统一 404。请求头 `X-Internal-Service-Token` 认证服务身份，用户 JWT 不能替代它。
6. 不再使用 `CORE_SERVICE_BASE_URL`：通过 Nacos 发现 `core-service`，由 LoadBalancer 选择实例、Feign 发起 HTTP 请求。连接/读取超时各 2 秒（不是整个调用严格 2 秒），关闭 Feign 默认重试之外的 LoadBalancer 重试，同时通过客户端级 `followRedirects=false` 禁止跟随重定向。`CoreDocumentAccessClient` 保留响应格式、正文字符数、文档/空间 ID、角色、权限版本检查。无服务凭据或 core 不可用时失败关闭，不降级使用票据旧权限。原有固定 URL 的 HTTPS 校验已移除；部署时须保护注册中心、限制服务网络访问并另行配置安全传输。
7. 验权后回到该 Channel 的 EventLoop，确认连接仍 active 且未超时关闭，再注册到 DocumentSession。断线后的晚到 RPC 不会注册。每连接最多一个进行中的验权；同文档重复 JOIN 幂等回复，换文档返回 ONE_DOCUMENT_PER_CONNECTION。
8. JOIN_ACCEPTED 的 data 是 `{documentId:"10",accessMode:"EDIT",permissionVersion:"20",contentSyncReady:false}`。OWNER/ADMIN→MANAGE，EDITOR→EDIT，VIEWER→VIEW；取本次权限查询结果，不要求旧票据版本等于当前版本。不伪造 ownerEpoch、durableHighWatermark、同步计划或正文 ACK。lastSeenServerSeq 目前只校验，不补发。
9. `sessions` 是当前 JVM 的 `ConcurrentHashMap<documentId,DocumentSession>`，每个会话按唯一 ChannelId 保存连接，不按 userId 去重。加入与“退出后移除空会话”通过 compute 原子完成，避免最后一人退出覆盖新加入。compute 里没有 RPC/数据库/等待。不新增表、不用 Redis 锁；不支持跨节点会话。
10. 已 JOIN 才允许 PING `{}`，返回同 requestId 的 PONG。LEAVE `{documentId:"10"}` 移除连接、返回 LEAVE_OK，再以 1000 关闭；重新加入需要新票据。非正常断线由 channelInactive 幂等清理。

错误是 WebSocket JSON 文本帧，不是 HTTP 响应。无身份 4401、无访问权限 4403、版本错误 4406、JOIN 超时 4408、验权依赖/队列不可用 4503。参数错误允许修正，第三次关闭 4400。ERROR 后发送 Close 帧，客户端不配合时一秒后兜底关闭。出站不可写时停止业务发送并以 4429 关闭，但这不等于完整正文背压方案。

两个服务的 local profile 提供相同、公开且仅用于本机的开发服务凭据。正式部署必须给两个进程设置同一高熵 `INTERNAL_SERVICE_TOKEN`，隔离 `/internal/**`，不得让公网网关转发内部接口；非 local 默认配置为空，会拒绝调用。共享凭据不是最终的 mTLS/服务身份体系。

JOIN 验权与成员变更不是跨服务事务，成功后尚无持续撤权。当前没有正文写入，不能把 JOIN 成功当成未来永久写权限。文档同步、持久化和多节点路由留给后续阶段。

core 已加入查询缓存：命中 Redis 不查询数据库，未命中才回源；成员等业务写入提交后更新已有缓存。collaboration 暂不直接读取这些内部 key，仍由 core 解释业务权限。默认 30 秒 TTL 只约束 core 基础数据缓存，**不约束已经 JOIN 的 Channel 权限寿命**；进程崩溃、外部 SQL 修改与连接撤权通知将另行设计。缓存范围及例外见 [数据模型 §14](../../../docs/04-data-model.md#14-查询缓存已实现2026-10-05)。

`RedisTicketBasicsTest` 用随机测试 key 验证连接，并验证 8 个并发请求中只有一个能通过 `getAndDelete` 取得值；不会消费真实票据。先启动 WSL Redis，在本服务目录运行：

```powershell
$env:COLLAB_REDIS_TEST='true'
.\mvnw.cmd test
```

未设置 `COLLAB_REDIS_TEST` 时真实 Redis 测试跳过。`TicketHandshakeIntegrationTest` 覆盖真实 WebSocket HELLO、重复/过期票据、非法来源/路径、并发仅一人成功和 Redis 故障拒绝。`RealtimeJoinTest` 无需 Redis/浏览器，用真实 HTTP/WebSocket 验证多人 JOIN、当前权限、断线清理、重复 JOIN、越权、格式错误、依赖失败、超时及晚到 RPC。GETDEL 需要 Redis 6.2+；故障转移的重放边界另行评估。

`CoreDocumentFeignIntegrationTest` 使用真实 Spring Feign/LoadBalancer 和两个临时 HTTP 实例，覆盖负载分配、内部请求参数与凭据、错误/畸形响应、读取超时、不重试、不跟随重定向。默认使用本地 SimpleDiscoveryClient，不需要 Nacos。传入以下参数则改用真实 Nacos，使用随机独立分组、不配置本地发现后备地址，结束时注销临时实例；不会注册到开发用 DEFAULT_GROUP。测试 HTTP 实例不是完整 core 应用，因此不替代 core 的数据库/权限业务测试。

```powershell
# 在 collaboration-service 目录，先启动 WSL Redis/Nacos。
$env:COLLAB_REDIS_TEST='true'
.\mvnw.cmd '-Dtest.nacos.server-addr=localhost:18848' test
```

2026-10-05 验证：collaboration 的 35 个测试全部通过，无跳过；真实 Nacos 分组下连续 6 次请求分配到两个临时实例，各 3 次。Redis 集成测试显式禁用 Nacos 注册，不污染开发实例列表。测试维护与执行由助手负责，用户专注业务实现。

HTTP 端口可用环境变量 `COLLAB_HTTP_PORT` 修改。默认只监听本机；`COLLAB_HTTP_ADDRESS` 用于显式调整绑定地址。

在本目录也可运行：

```powershell
.\mvnw.cmd test
.\mvnw.cmd package
.\mvnw.cmd spring-boot:run
```

在仓库根目录只构建本服务及父工程：

```powershell
.\backend\services\collaboration-service\mvnw.cmd -pl backend/services/collaboration-service -am verify
```

生成的独立可执行包为 `target/collaboration-service-0.1.0-SNAPSHOT.jar`。父 POM 只统一版本与构建设置，不会把两个服务合并成一个进程。
