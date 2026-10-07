# collaboration-service

独立的 Java 21 Spring Boot 应用，继承仓库根目录父 POM，与 `core-service` 分别启动、分别打包。不依赖 core-service 的 JAR，也不扫描它的包。

## 当前骨架

- Spring MVC：HTTP 管理入口，默认 `127.0.0.1:8081`，避免与 core 的 8080 冲突。
- Actuator：仅公开 `/actuator/health`，不显示内部详情。
- Validation：供后续消息/配置校验使用。
- Netty transport、codec-http、handler：为后续自定义 WebSocket 服务准备，版本由继承的 Spring Boot BOM 管理。
- Spring Boot Test：启动真实随机端口 HTTP 服务，验证无数据源也能启动、健康检查返回 UP。

**8081 是 HTTP 管理端口；启用 `realtime-dev` profile 后，Netty 另行监听 `127.0.0.1:8082/realtime`。** 当前实现 ticket 鉴权、HELLO/JOIN、最新权限复核、单 JVM 文档会话、PING/PONG 和 LEAVE/断线清理。不再接受普通字符串 echo；不支持 Yjs/正文写入。默认不启用该 profile，禁止把开发服务暴露公网。

`RealtimeServer` 管理监听 Channel、acceptGroup 和 ioGroup。正常退出和绑定端口失败都会释放资源。每个浏览器连接创建自己的 pipeline/handler；DocumentSessionService 是 Spring 单例，所有连接共享它管理的文档会话集合。

已引入 Spring Data Redis、Nacos Discovery、OpenFeign、LoadBalancer 和 RocketMQ 官方 Java SDK 5.2.2。`local` profile 连接与 core-service 相同的 Redis（默认 localhost:16379、DB 0），并启用 Nacos（localhost:18848；控制台为 localhost:18080）。未引入关系数据库、MyBatis、Flyway 或 core-service 的 JAR。JOIN 通过 Feign 按 `core-service` 服务名选择实例，独立 HTTP 调用 core 内部接口，不直接查询其数据库。默认 profile 不启用 Nacos、不检查 Redis、不连接 MQ；local profile 的健康检查会检查 Redis。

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
