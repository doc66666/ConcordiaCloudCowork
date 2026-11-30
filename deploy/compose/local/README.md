# 本地基础设施

所有命令在 `FedoraLinux-43` WSL 中以 `root` 执行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
systemctl start docker
docker compose up -d
docker compose ps
```

这台机器会在最后一个 WSL 前台会话退出后自动关闭发行版，因此开发期间请保留这个 WSL 终端窗口；关闭 WSL 会同时停止 Docker 与所有容器。

本机端口：

- PostgreSQL：`localhost:15432`
- Redis：`localhost:16379`
- Nacos client/API：`localhost:18848`
- Nacos gRPC：`localhost:19848`
- Nacos console：`http://localhost:18080/index.html`
- 普通文件私有对象存储（可选 `files` profile）：`http://127.0.0.1:19000`，RustFS 1.0.3；启动、Core 配置及限制见 [FILES.md](../../../backend/services/core-service/FILES.md)。

PostgreSQL 使用主机端口 `15432`，避免与 Windows 上已有的 PostgreSQL `5432` 冲突；容器内部仍使用标准端口 `5432`。

本地开发环境的 PostgreSQL 和 Redis 密码统一为 `123456`。这些简单密码只能用于本机开发环境。

Redis 使用固定镜像 `redis:8.10.1-alpine`，开启 AOF，并使用 `noeviction` 让容量问题显式失败。Redis 只保存限流、短时缓存和一次性 ticket 等可过期数据，不保存用户、refresh session 或权限事实。

`local` profile 会通过 Flyway 写入两个本地开发用户。两个账号的密码都是 `DevPass123!`：

- `alice@concordia.local`：正常账号。
- `disabled@concordia.local`：禁用账号，用于登录失败分支。

种子数据位于 `src/main/resources/db/local`，其他环境不得把该目录加入 Flyway locations。

Nacos 3 的服务端 readiness 地址是 `http://localhost:18848/nacos/v3/admin/core/state/readiness`。

在 IDEA 的 `CoreServiceApplication` Run Configuration 中启用 `local` profile，并配置：

```text
SPRING_PROFILES_ACTIVE=local
POSTGRES_PASSWORD=123456
REDIS_PASSWORD=123456
NACOS_DISCOVERY_ENABLED=true
NACOS_SERVER_ADDR=localhost:18848
```

应用启动后检查 `http://localhost:8080/actuator/health`，总状态、`db`、`redis` 和 `discoveryComposite` 都应为 `UP`。

停止容器但保留 named volume：

```bash
docker compose down
```

不要日常执行 `docker compose down -v`，它会删除 PostgreSQL、Redis 与 Nacos 的本地数据。

## RocketMQ 入门环境（可选 profile，2026-10-06）

当前固定镜像 `apache/rocketmq:5.5.0`、Java SDK `rocketmq-client-java:5.2.2`。服务端官网已有 5.5.1 发布，但部署时官方 Docker 仓库尚无对应 tag，所以固定实际可用的 5.5.0，不使用 `latest`。本机单 Broker，不是高可用集群。

在 WSL root 终端运行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose --profile mq up -d --wait --wait-timeout 120 mq-namesrv mq-broker
bash rocketmq/init-topics.sh
docker compose --profile mq ps
```

- NameServer 管理 MQ 路由，使用 Compose 内部地址 `mq-namesrv:9876`，不需要宿主机映射，也不是 Nacos。
- Broker 保存消息，并以 `--enable-proxy` 在同一进程启动 Proxy。
- Windows Java 客户端连接 `127.0.0.1:18081`（gRPC），容器内也用 18081，避免路由返回端口与映射不一致。容器内部 remoting 为 18082，不对宿主机暴露。
- `mq-volume-init` 是一次性目录权限初始化容器，正常状态为 Exited (0)，不是第三个常驻 MQ 服务。只给专用 volume 根目录设置 UID 3000 所有者，Broker 仍以镜像非 root 用户运行。
- `mq_store`、`mq_logs` 保存数据和日志。`SYNC_FLUSH` 不等于副本高可用；停止服务不会删卷，`down -v` 会删掉 MQ 数据。
- 没有配置 ACL，Java 学习 profile 禁用 TLS，因此只绑定回环地址，禁止将此配置原样用于公网。
- Compose healthcheck 仅检查端口；真正可用性由 Topic 初始化及 Java SDK 收发测试确认。

初始化脚本可重复运行，建立两个 NORMAL Topic：`permission-events`（业务）和 `ccw-mq-learning`（实验），以及收发测试组 `ccw-mq-learning-consumer` 和 collaboration 学习组 `ccw-mq-learning-collab-node-a`、`ccw-mq-learning-collab-node-b`。两个 collaboration 学习实例使用独立组各自获知消息；当前 Listener 只解析日志，不订阅真实权限事件。配置步骤见 collaboration-service/README.md。

IDEA 的 core 启用 `local,mq-dev`（环境变量方式：`SPRING_PROFILES_ACTIVE=local,mq-dev`）。仅 `local` 不连接 MQ。启用后创建 Producer、获取 Topic 路由，并注册 Outbox 定时投递器，自动发送到期业务事件；先启动 MQ 再运行这个 profile。

`RocketMqConfig` 只声明 SDK 工厂、连接配置与一个可复用的 Producer；Spring 关闭时调用 Producer.close。请求超时 3 秒、SDK 最多尝试 3 次，发送超时不代表服务端一定没收到，未来 Outbox 仍需处理重试和去重。

已提供独立测试 `RocketMqSmokeTest`，无需启动 core HTTP 服务，只需 Windows PowerShell：

```powershell
$env:JAVA_HOME='D:\Corretto\jdk21.0.12_9'
$env:ROCKETMQ_SMOKE_ENDPOINTS='127.0.0.1:18081'
& 'D:/apache-maven-3.9.12/bin/mvn.cmd' -B -ntp -f backend/services/core-service/pom.xml '-Dtest=RocketMqConfigTest,RocketMqSmokeTest' test
```

测试发送固定内容（唯一 Tag/Key），打印 `SEND_CONFIRMED`、`RECEIVED`、`ACK_CONFIRMED`，核对消息 ID/内容并确认消费，结束时关闭客户端。不清空队列，实验消息按保留策略清理；不要并发运行同一学习消费组的多个测试。未设置 `ROCKETMQ_SMOKE_ENDPOINTS` 时跳过该真实 MQ 测试。

当前已有 Publisher、定时投递器以及按 eventId + claimToken 条件确认成功/安排重试。collaboration 消费、集群分发和 Channel 撤权尚未接入。

### Outbox 批量投递参数

参数统一在 core 的 `application.yml` 中声明：

```yaml
outbox:
  lease-seconds: 30
  dispatch:
    interval-ms: 500
    initial-delay-ms: 5000
    batch-size: 4
    worker-count: 4
    retry-delay-seconds: 5
```

| 配置 | 含义 | 环境变量 |
|---|---|---|
| `outbox.lease-seconds` | 领取租约秒数，正数 | `OUTBOX_LEASE_SECONDS` |
| `outbox.dispatch.interval-ms` | 一轮领取/提交结束后到下一轮的间隔，毫秒 | `OUTBOX_DISPATCH_INTERVAL_MS` |
| `outbox.dispatch.initial-delay-ms` | 首次执行等待毫秒数 | `OUTBOX_DISPATCH_INITIAL_DELAY_MS` |
| `outbox.dispatch.batch-size` | 每轮最多领取条数，1～100 | `OUTBOX_DISPATCH_BATCH_SIZE` |
| `outbox.dispatch.worker-count` | 每实例工作线程数及在途任务上限，1～100 | `OUTBOX_DISPATCH_WORKER_COUNT` |
| `outbox.dispatch.retry-delay-seconds` | 发送失败后延迟重领秒数，正数 | `OUTBOX_RETRY_DELAY_SECONDS` |

`dispatchOnce()` 先通过 Semaphore.tryAcquire 预约空闲处理名额，再用一条 SQL 领取至多 `min(batch-size, 空闲名额)` 条。无空闲名额不查库；不足数量则归还多余名额。领取事务提交后，事件分别交给可复用线程池的 `dispatchOne()`；不等待网络发送完成。每条任务在 finally 中归还名额。队列长度有界且总在途数受名额限制，避免把大量已领取任务排队到租约过期。线程池拒绝提交时，尝试条件回写安排重试，回写失败仍可由过期接管恢复。

例如线程数 4、批量上限 10、已有 3 条正在处理，本轮只会领取 1 条。增加 batch-size 不会绕过线程上限。500ms 是领取/提交后的间隔，仍受数据库领取耗时影响，不保证严格每 500ms 一次；吞吐与发送耗时、工作线程数和下游容量有关，当前未做性能测试。

当前所有参数在启动时读取，**不是 Nacos 热更新已实现**。未来接入 Nacos Config 可沿用相同 key；构造器中的 @Value 不会自行刷新，@Scheduled 的字符串间隔也在任务注册时解析。实现热更新还要分别处理参数快照、任务重新调度，以及线程池与 Semaphore 容量的一致调整；不能只刷新 worker-count 字段就认为并发上限已变化。现阶段修改配置后重启应用。并发投递可以使事件发送顺序变化，消费端仍需按版本处理旧消息和重复消息。

仅停止 MQ：`docker compose --profile mq stop mq-broker mq-namesrv`。包含 MQ 一起停止并移除容器但保留卷：`docker compose --profile mq down`。

当天结束时，在 WSL root 终端执行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose down
systemctl stop docker.socket docker.service containerd.service
exit
```

随后在 Windows PowerShell 执行：

```powershell
wsl --shutdown
```
