# collaboration-service

独立的 Java 21 Spring Boot 应用，继承仓库根目录父 POM，与 `core-service` 分别启动、分别打包。不依赖 core-service 的 JAR，也不扫描它的包。

## 当前骨架

- Spring MVC：HTTP 管理入口，默认 `127.0.0.1:8081`，避免与 core 的 8080 冲突。
- Actuator：仅公开 `/actuator/health`，不显示内部详情。
- Validation：供后续消息/配置校验使用。
- Netty transport、codec-http、handler：为后续自定义 WebSocket 服务准备，版本由继承的 Spring Boot BOM 管理。
- Spring Boot Test：启动真实随机端口 HTTP 服务，验证无数据源也能启动、健康检查返回 UP。

**8081 是 HTTP 管理端口；启用 `realtime-dev` profile 后，Netty 另行监听 `127.0.0.1:8082/realtime`。** 当前已强制验证短期 ticket，仅回显文本 `服务器收到：<内容>`，不是正式协作协议，不支持 JOIN/Yjs/正文写入。默认不启用该 profile，禁止把开发 echo 暴露公网。

`RealtimeServer` 管理监听 Channel、acceptGroup 和 ioGroup。正常退出和绑定端口失败都会释放资源；测试覆盖真实 WebSocket 回显、关闭和端口占用场景。每个浏览器连接创建自己的 pipeline/handler。

已引入 Spring Data Redis，`local` profile 连接与 core-service 相同的 Redis（默认 localhost:16379、DB 0）。未引入关系数据库、MyBatis、Flyway、Nacos、MQ 或对 core-service 的依赖。默认 profile 的独立骨架/echo 不检查 Redis；local profile 的健康检查会检查 Redis。现在也没有可供外部调用的正式业务接口，不应部署为公网服务。

## 在 IDEA 运行

1. 在 Maven 工具窗口重新加载仓库根 `pom.xml`，确认两个服务都出现在列表中。
2. 项目 SDK 与 Maven Runner 使用 JDK 21。
3. 直接运行 `com.concordia.cloudcowork.collaborationservice.CollaborationServiceApplication`。无需 local profile，无需先启动 Docker。
4. 访问 `http://127.0.0.1:8081/actuator/health`，应返回 `{"status":"UP"}`。

学习鉴权 echo 时，在 IDEA 的 Active profiles 填 `local,realtime-dev`，先启动 WSL Redis、core-service 和前端。在前端打开文档，点击“建立实时连接”，连接成功后“发送测试消息”。直接连接不带 ticket 的 URL 会被拒绝。环境变量 `REALTIME_PORT` 可修改 Netty 端口，同时要修改 core 的 `REALTIME_PUBLIC_URL`；它与 HTTP 管理端口独立。

握手流程：HTTP 解码 → 聚合完整请求 → WsTicketHandshakeHandler → WebSocketServerProtocolHandler → 文本回显。验票成功前不会发送 HTTP 101；票据消费使用 GETDEL，JSON 校验通过后直接放进 Channel 的 IDENTITY 属性，不再转换模型。失败不会回填票据；重试必须申请新票据。两个 Java 应用仅共享 Redis JSON 契约，不引入彼此的 JAR。

Origin 必须与白名单完全一致，默认允许 `http://127.0.0.1:5173` 和 `http://localhost:5173`；可用 `REALTIME_ALLOWED_ORIGINS` 逗号分隔覆盖，不支持通配符。非浏览器测试也要提供 Origin。该检查不能代替票据认证。路径精确为 `/realtime`，query 只允许一个 ticket。非法/过期/重复票据返回 401，非法来源 403，错误路径 404，Redis 故障 503，均关闭连接。

同步 Redis 查询在独立 authWorkers 执行（4 线程，每个执行器队列上限 64），不阻塞 I/O 线程；队列满拒绝、握手读空闲超时关闭，不匿名降级。握手成功后移除验票处理器与握手读超时，后续帧走 I/O 线程。应用级心跳、连接数/帧频率限制、权限撤销、JOIN 和生产级背压尚未实现。`StringRedisTemplate` 由 Spring Boot 自动配置，不需要 Redisson 锁。

`RedisTicketBasicsTest` 用随机测试 key 验证连接，并验证 8 个并发请求中只有一个能通过 `getAndDelete` 取得值；不会消费真实票据。先启动 WSL Redis，在本服务目录运行：

```powershell
$env:COLLAB_REDIS_TEST='true'
.\mvnw.cmd test
```

未设置 `COLLAB_REDIS_TEST` 时真实 Redis 测试跳过，其他测试仍运行。`TicketHandshakeIntegrationTest` 额外覆盖真实 WebSocket 成功回显、重复/过期票据、非法来源/路径、并发仅一人成功和 Redis 故障拒绝。GETDEL 需要 Redis 6.2+；故障转移的重放边界需另行评估。当前验证的是接入身份，不是持续文档权限，JOIN 时必须重新检查权限。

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
