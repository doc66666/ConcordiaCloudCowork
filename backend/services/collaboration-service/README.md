# collaboration-service

独立的 Java 21 Spring Boot 应用，继承仓库根目录父 POM，与 `core-service` 分别启动、分别打包。不依赖 core-service 的 JAR，也不扫描它的包。

## 当前正式设计：软亲和、跨节点兜底、增量耐久与快照分离（2026-10-20）

根据项目所有者决定，实验路线正式纳入 `backend/development`，不再作为独立候选搁置；保留实验分支与逐步提交历史。已有测试分支保留作归档，后续验收另建带主题和时间戳的测试分支。默认采用软亲和和提示唤醒，跨节点同步始终保留，fixed/spread/纯轮询用于诊断与回退。

**验收更新（2026-10-22）：** 早期 `aa93985` 三阶段、后续诊断复验与最新原驱动/两分片对照均已归档，统一见[测试记录索引](../../../docs/testing/README.md)。最新冻结提交 `79c226c` 的六轮对照全部通过，正式档为 100 连接/全体合计 100 更新每秒/60 秒，客户端与 PG 全文一致；不是跨节点分散连接容量或生产全栈验收。旧 500/50 与复验失败记录仍保留，真实 Nacos/MQ 容量和长期内存平台仍未证明。当前固定验收任务已收尾，不自动追加压测。

### 验收收尾：失败诊断与分阶段计时（2026-10-21）

`DocumentClusterLoadTest` 在正常结束、无效负载、发压器退出或断言失败的 `finally` 中，先停止发压协调器，再对专用 PG 做有预算的只读诊断，最后清理。输出 `target/cluster-load/<scope>/persistence-diagnostics.json`，独立于仍保留的成功全文验收 `durable-checks.json`。

- 默认预算 10 秒，`-Dload.diagnostic-seconds=0..15`；0 明确标记 DISABLED，不冒充已检查。连接/网络 1 秒、SQL 750ms、锁等待 500ms，不重试、不触发归档/快照、不读正文 bytea。进程被强杀/OOM 时无法保证 finally，必须依赖外层监督器留证，不能延长资源保护期限。
- 每篇文档同一条 SELECT 返回归档/快照水位、原始更新数量/最小最大序号、已宣布耐久区间的缺口数量、快照滞后、删除与恢复标识。缺少客户端完整证据标 UNKNOWN，不能分摊全局 ACK 数到每篇文档。后台归档仍可能推进，跨文档不是同一时刻。
- OBSERVED 仅表示诊断执行完成；STRUCTURALLY_CONSISTENT 仅表示计数/水位结构吻合，不是正文校验或容量 PASS。clientCountShortfall 是数量差，不是逐 operation 的丢失鉴定。查询失败、预算耗尽、未初始化和禁用均留显式状态；原负载失败保留，诊断异常不遮盖主异常。
- Maven 对 FAILED/OVERLOADED_OR_INVALID 也以失败结束；外部正确性、路由、驱动有效性、SLO 门禁仍须执行。无效负载不得继续升档。

新增 `ccw.document.stage` Timer（Prometheus: `ccw_document_stage_seconds_*`），标签仅固定 `stage/outcome`，不带用户或文档 ID，抓取不触发 I/O：

| stage | 计时边界 |
|---|---|
| codec_validate / redis_append | 原有追加路径的校验 / Redis 追加调用；不增加 RPC |
| archive_due_delay | 已有 due 查询中由数据库时钟计算的任务到期滞后；不是单条增量的端到端等待 |
| archive_read | 读取有界 Redis 待归档批次 |
| archive_transaction | 原有归档事务开始至提交/失败返回，含读日志、SQL 与提交 |
| archive_commit | 事务回调成功结束至事务管理器返回，含提交与清理；不是纯 PG 服务端 commit 时间，回滚不计入成功 |
| watermark_publish_transaction | 归档提交后，原有重新锁行与 Redis 耐久水位发布事务 |
| broadcast_queue / broadcast_write | 投递到 Channel EventLoop 的等待 / 任务开始到写完成或失败；不是浏览器应用完成 |
| progress_queue | PROGRESS 通知进入 EventLoop 的等待；不是整个持久化确认延迟 |

总归档计时包含子阶段，不能相加重复计算；未新增逐更新时间戳、每条 SQL、共享状态或缓存。提交失败不增加已归档计数、不发布耐久水位；Redis 发布失败不抹去已经提交的事实。协议、锁、ACK 与快照调度保持不变。

实现当时的本地检查仅为编译和离线定向检查：协作 17 项、Core 路由 3 项、Node 工具 40 项通过，没有启动服务、WSL/Docker 或执行负载。后续真实依赖诊断复验和云端对照已完成，具体覆盖与失败边界以[对应版本报告](../../../docs/testing/README.md)为准；不从 mock 测试推导容量，也不把计时均值当作尾延迟的唯一原因。

### 两个持久化进度

| 字段 | 含义 | 推进者 |
| --- | --- | --- |
| `document_state.archived_seq` | 已连续写入 PostgreSQL 增量表的水位（durableSeq） | 增量归档任务 |
| `document_state.snapshot_seq` | `snapshot` 二进制实际覆盖的水位 | 独立快照任务 |

例如快照到 80、durable 到 100：81～100 已经安全存入增量表，不需要等快照合并才通知客户端。WS `PROGRESS.archivedSeq` 字段名不变，表示**数据库已提交增量**，不是快照进度；普通 UPDATE_ACK 仍只表示 Redis 接收。

数据流：

1. 浏览器更新 → Java 验证 → Redis 原子追加 → UPDATE_ACK → 各节点读取日志并广播。在线追加仍不访问 SQL。
2. 原归档调度器批量读取 Redis → **同一短事务 INSERT 增量 + 更新 archived_seq** → 提交后发布 Redis 耐久水位。此链路不调用 codec，也不读取/重写快照 bytea。
3. 独立快照调度器每秒找任务，按文档默认间隔 10 秒重访；短事务领取并延期 60 秒，然后释放行锁，事务外读取已落库增量并调用 codec。进程失败后任务可重新领取，CAS 防止迟到结果覆盖新快照、删除或恢复换代。
4. 每轮最多 4096 条/4 MiB 原始增量，codec 子批最多 64 条，先合成 delta，再通过 `/merge-snapshots` 与旧快照合并一次。10 秒计算预算在批次之间检查，不强行取消执行中的 RPC。允许快照滞后；单个快照仍有 8 MiB 上限。
5. 新连接收到旧快照，再从 Redis 追尾；Redis 已裁剪的部分从 PG 增量表补齐。Redis 丢失时重建到 **durable 水位**，不是 snapshot 水位。恢复降级基线同样合并已落库尾部，不能丢掉已确认耐久的数据。

原始 PG 增量**不因快照完成而删除**，仍用于重放、去重与 Redis 重建。文档永久删除继续走既有清理任务。这里优化快照重写及 WAL 压力，并不宣称解决历史增长或所有存储瓶颈。快照长期失败会增加重连追赶成本，应观察新增 `ccw.document.store.snapshot.lag`，不能只看 Redis→PG 积压。

可配置：`DOCUMENT_SNAPSHOT_INTERVAL_MS=10000`、`DOCUMENT_SNAPSHOT_MAX_UPDATES=4096`、`DOCUMENT_SNAPSHOT_MAX_DELTA_BYTES=4194304`。当前为启动配置，不宣称 Nacos 动态刷新。已有 archive 批量、间隔和写入池参数不变。

### 软亲和只选择新连接入口

Core 新增 `REALTIME_ROUTING_MODE`：

- `fixed`：沿用 `REALTIME_PUBLIC_URL`，不查询服务发现；用于不启动 Nacos 的单节点开发或外部 LB。
- `spread`：从符合条件的发现实例中随机选择，可用于对照/回退。
- `soft-affinity`（默认）：按 documentId 与候选公网 WS 地址做 rendezvous hashing，同一候选集下相同文档稳定选中同一节点；不是强制 leader。

`DOCUMENT_WAKEUP_ENABLED=true` 默认为启用；Redis Pub/Sub 仅发送“这个文档有更新”的提示，正文仍从日志读取，100ms 轮询始终兜底。关闭此开关只是退回纯轮询，不改变正确性协议。

Nacos 中 collaboration 实例需有 `realtime-enabled=true` 和 `realtime-public-url` 元数据。前者由 `realtime-dev` profile 设置；后者取该实例自己的 `REALTIME_PUBLIC_URL`，本机默认使用其 Netty 端口。**Nacos HTTP 注册端口不是 WS 端口。** 不暴露或拼接管理端口给浏览器。生产入口必须配置可达的 `wss://` 地址及代理；当前 Netty 开发监听仍只在本机，这次没有改为公网监听。

下次启动采用以下配置（本次未执行）：

```text
collab-A: COLLAB_HTTP_PORT=8081, REALTIME_PORT=8082, REALTIME_PUBLIC_URL=ws://127.0.0.1:8082/realtime
collab-B: COLLAB_HTTP_PORT=8083, REALTIME_PORT=8084, REALTIME_PUBLIC_URL=ws://127.0.0.1:8084/realtime
两个 collab: profiles=local,realtime-dev,content；共享相同正文 scope、Redis、PG 和票据 Redis
所有 Core: REALTIME_ROUTING_MODE=soft-affinity（默认值；不启动 Nacos 时显式设为 fixed）
```

客户端网络失败后的自动重试会申请新票据，并传 `failedEndpoints`（最多 3 个、不含 ticket 的地址）。Core 只在当前候选中排除它们，不接受前端指定任意目标、不因此全局下线节点、更不绕过权限。全部候选不可用返回 503，保留本地草稿；手动重试清除本次排除记录。固定路由模式保留原重试行为。发现服务的健康状态可能滞后，客户端排除正是补救手段之一，不承诺即时发现所有故障。

节点重启/增减后不会强迁已有 socket。即使一个文档暂时分布在多节点，共享日志、跨节点广播、重放、权限失效仍工作。不引入“每个 Java 实例独占一台 PG”、严格文档所有权租约或强制搬迁。

### 迁移与后续验收

以下保留架构接纳时的迁移顺序与验收范围；测试是否已执行以[测试记录索引](../../../docs/testing/README.md)为准，不是本次追加任务。

1. 先在新测试环境保存归档库备份，**停止所有旧版 collaboration 实例**。旧版本把 archived_seq 当作完整快照水位，禁止与新版本混跑。
2. 正常构建、部署新的 codec（新增 `/merge-snapshots`），再启动新版 collaboration 执行幂等 schema 升级。旧 worker-only `Dockerfile.local-patch` 仅适合上次正则修复，**不能用于本次**，因为 HTTP server 也新增了路由。
3. 升级将历史 snapshot_seq 初始化为 archived_seq，此后仅回填 NULL，重启不把落后的快照误标成最新。不要直接把应用降回旧版；回滚应恢复兼容备份或做专门的数据迁移。
4. 先验证增量事务回滚、codec 故障不阻塞耐久、快照 CAS、删除竞态、旧快照追尾、Redis 丢失和恢复基线。对应测试源码已调整/补充，执行覆盖按各次冻结版本的报告核对。
5. 再验证真实 Core→Nacos→票据→两个 WS 节点的选路/故障回退；历史负载路由器是受控替身，不能替代这项生产链路验收。
6. 最后在同一版本比较 spread/soft-affinity 长时间负载：分别观察 durable 延迟/积压、snapshot 积压、首次加入追赶、CPU/内存和 SQL/WAL；再测 500 在线、部分活跃编辑。上一轮成绩不能当作本轮成绩。

负载与故障测试的 PG 全文验收现改为“快照 + durable 尾部”，不强求周期快照恰好追平；计时新增 metadata、save_snapshot、merge_snapshots 分项。测试结果应显式区分增量落库成功与快照追赶成功。

## 当前骨架

- Spring MVC：HTTP 管理入口，默认 `127.0.0.1:8081`，避免与 core 的 8080 冲突。
- Actuator：默认仅公开 `/actuator/health`，不显示内部详情；可选 `observability` profile 在独立本机端口提供指标。
- Validation：供后续消息/配置校验使用。
- Netty transport、codec-http、handler：为后续自定义 WebSocket 服务准备，版本由继承的 Spring Boot BOM 管理。
- Spring Boot Test：启动真实随机端口 HTTP 服务，验证无数据源也能启动、健康检查返回 UP。

**8081 是 HTTP 管理端口；启用 `realtime-dev` profile 后，Netty 另行监听 `127.0.0.1:8082/realtime`。** ticket 鉴权、HELLO/JOIN、权限复核、PING/PONG 和 LEAVE 可独立使用；再加 `content` profile 启用 Yjs 正文同步及后台归档。开发监听只绑定本机，不直接暴露公网。

`RealtimeServer` 管理监听 Channel、acceptGroup 和 ioGroup。正常退出和绑定端口失败都会释放资源。每个浏览器连接创建自己的 pipeline/handler；DocumentSessionService 是 Spring 单例，所有连接共享它管理的文档会话集合。

## 瞬时写入过载：定位与有界缓冲（2026-10-19 续）

以下为实验当时的历史记录，代码版本和成绩不随主干整合而改变。写入修复为 `e3bae9f`、codec 修复为 `9b2b874`，最终压测源码冻结于 `c51c1bc`。当时通知默认关闭、测试显式启用；当前默认及正式设计以上方 2026-10-20 章节为准。

### 原因证据与修复边界

原写入池只有 4 条线程、16 个排队位置。线程正在等待 codec/Redis 时，后续请求仍继续到达；队列满会抛出拒绝异常，转为 `SERVER_OVERLOADED` 和 WebSocket 4503，**不是数据库容量耗尽，也不代表 CRDT 合并错误**。亲和会把热点文档的写入集中到这个池，更容易暴露它对短突发的容忍不足。

本轮增加了仅测试环境启用的有界时间线，记录提交、开始执行、完成以及 codec/Redis 分项耗时。自然重跑并不总会失败，说明旧问题具有间歇性。此前失败时没有逐事件记录，不能倒推断言其具体暂停一定来自 Redis、JIT 或 GC。

可控验证：前四次真实 codec 校验各额外延迟 200ms，其余 RPC/Redis/归档照常执行，200 更新/秒保持不变。旧队列在约 0.105 秒时已发送 22 条、尚无接收确认，产生 2 次过载并断连。修改后实际前四次校验约 232–243ms，观察到队列约 46 个等待任务、排队最长约 221ms，完整 5 秒预热＋20 秒正式发压通过，5000 条更新及 PG/32 个接收端核对通过。**这是验证故障机制的注入实验，不是宣称自然环境每次都有 200ms 网络延迟。**

最终未注入故障的 100/s 亲和长测也采样到 29 个排队任务，仍无拒绝；扩大后的缓冲确实被使用。不过该场发压计划最大滞后约 326ms，分散场约 488ms，固定到达工具随后会追发。它们都未达到工具的 1 秒失效阈值，但不能把这种同机发压抖动误认为全部来自后端依赖，更不能声称输入每 10ms 都毫无偏差。

修复不是增加线程，也不是无限排队，而是三道明确上限：

| 配置 | 默认 | 约束 |
|---|---:|---|
| `DOCUMENT_LOG_WRITE_WORKER_COUNT` | 4 | 不改变同时执行数量 |
| `DOCUMENT_LOG_WRITE_QUEUE_CAPACITY` | 64 | 暂存短突发，满仍拒绝 |
| `DOCUMENT_LOG_WRITE_MAX_PENDING_BYTES` | 16777216 | 排队＋执行中的更新载荷合计 16MiB，原子预留/释放 |
| `DOCUMENT_LOG_WRITE_MAX_QUEUE_WAIT_MS` | 500 | 开始业务前检查；等待过久的任务不执行 codec/Redis，返回可重试错误 |

500ms 是执行前的排队期限，不是整个请求的超时；工作线程取出任务时才检查，不会另起定时器在 500ms 那一刻将任务移出队列，因此也不承诺 500ms 内返回错误。已经开始的 Redis 操作不会因该期限取消，避免把“结果未知”误报为“没有写入”。接收确认依然必须等 Redis 追加成功。字节预算只统计业务载荷，不代表 JVM 总内存；Netty 缓冲、对象、序列化和其他连接资源另外占内存。参数均为启动配置，尚非 Nacos 热更新。

`DocumentRealtimeService.write(payloadBytes, action)` 在入队前预留预算，拒绝、失败和执行结束都释放；对外返回独立 Future，调用者取消不能提前释放预算或取消未执行的供应任务而泄漏预算。原来的每连接最多 4 个在途更新保持不变。新增指标 `ccw_document_write_queue_wait_seconds`、`ccw_document_write_pending_bytes`、`ccw_document_write_admission_rejected_total{reason="byte_budget|queue_deadline"}` 区分排队、内存和期限拒绝。过载保护没有被关闭，不承诺无限负载或依赖长时间故障下永不掉线。

### 压测工具修正

旧排空检查把 `samples.filter(...)` 放在每个客户端的每条历史水位查找内部，长测会出现近似二次遍历，把单进程模拟客户端卡住。`it-b2aec292-9ee3-42` 因此被主动中止并完成隔离数据清理，不能作为长测通过结果。修正为预计算每篇文档期望条数、检查最新归档水位，持久化延迟用有序水位二分查找；只保存发生变化的水位，仍检查水位不得倒退。逐连接连续序号已防重复，因此接收完成计数无需再为每条更新保存 UUID 集合；每条更新的载荷/CRC、每个接收端 Yjs 应用及最终 PG 核验不减少，APPLIED 帧也不减少。

支持单档 600 秒测量，输出 `minuteWindows`，逐分钟观察接收、远端应用、保存确认、发送计划偏差；保持固定到达速率，不能通过少发请求制造吞吐通过。单机发压与依赖共享资源的限制仍在，不能当作生产容量上限。

### 长测发现的大快照校验缺陷

200/s 的第一轮长测后段不只出现归档积压，还持续记录 codec 的“Invalid or oversized Yjs content”。排查发现 worker 原先的 Base64 校验使用重复四字符组的正则，合法多 MiB 输入也可能触发 V8 `RangeError: Maximum call stack size exceeded`，被通用错误处理误报成非法内容。本地 Node 24.12.0 对 4MiB 字节编码后的字符串已复现；这个边界不是协议规定的 8MiB 快照上限，且具体引擎边界可能变化。

修正为分别检查长度、末尾 padding，再以不含重复组的单字符类扫描非法字符，最后仍执行解码字节数限制与 `Y.decodeUpdate`。没有放宽单次更新 1MiB、快照 8MiB 或批次 64 条的限制。新增真实 codec worker 用例覆盖 4MiB Yjs 快照合并/物化、非法 padding/字符和大小边界。测试部署版本在结果文件中分别记录，旧 codec 的长测不能冒充最终版本结果。

实际 Node 22.23.3 容器也完成相同 SHA-256 载荷的前后探针：旧接口 HTTP 400，新接口 HTTP 200，合并后物化正文一致。Docker Hub 当时不可达，实验使用 `Dockerfile.local-patch` 从已检查的旧 codec 镜像 ID 构建不可变补丁镜像，只替换 worker，没有升级 Node/依赖；旧镜像保留回退标签。正常发布仍应按标准 `Dockerfile` 完整构建。镜像 ID、探针数值与源码版本记录在结果文件中。

复现：先启动本页说明的文档依赖，在本模块目录使用 Java 21：

```powershell
$env:COLLAB_LOAD_TEST='true'
& D:/apache-maven-3.9.12/bin/mvn.cmd -o '-Dmaven.repo.local=D:/apache-maven-3.9.12/mvn_repo' '-Dtest=DocumentClusterLoadTest' '-Dbenchmark.node=D:/nodejs/node.exe' '-Dload.routing=affinity' '-Dload.wakeup=true' '-Dload.cases=hot32-200' '-Dload.seconds=600' '-Dload.mixed=true' test
```

另选 `hot100-100` 测 100 连接单文档；改 `-Dload.routing=spread` 做分散连接对照。可控延迟用 `-Dload.codec-first-delay-ms=200 -Dload.trace=true -Dload.seconds=20`，队列对照用 `-Dload.write-queue=16|64`。这些故障注入只在测试 classpath 中，生产代码没有故障开关。

`../yjs-codec/scripts/run-overload-soak.ps1` 顺序执行亲和 100/s、分散 100/s、亲和 200/s 三个 600 秒场景，每组重启独立 JVM，默认不注入故障。完整环境/身份/客户端限制沿用下方亲和实验说明。

### 最终版本长测结果

前三组之后又补了分散 200/s 对照，命令只改为 `-Dload.routing=spread -Dload.cases=hot32-200`，其余参数和源码不变。以下四组均为 **5 秒预热＋600 秒正式发压**，固定到达速率；每组两个独立 JVM、每个 384MiB 堆、4 条写入线程，队列 64，归档批次仍为 32，均开启通知＋轮询兜底。未放宽每条消息校验、接收确认或 PG 保存确认条件。

| 路由 / 单文档负载 | 正式接收确认 | 发出→其他客户端应用 p95 | PG 保存确认 p95 | 排空 / 结论 |
|---|---:|---:|---:|---|
| 亲和 / 100 连接 / 100/s | 60,000/60,000 | 20.3ms | 1.205s | 0.83s；通过 |
| 分散 / 100 连接 / 100/s | 60,000/60,000 | 17.4ms | 1.208s | 0.27s；通过 |
| 亲和 / 32 连接 / 200/s | 120,000/120,000 | 35.5ms | 不给出完整 p95：样本不全 | 60s 超时；未获保存确认 28,372 条 |
| 分散 / 32 连接 / 200/s | 120,000/120,000 | 44.4ms | 不给出完整 p95：样本不全 | 60s 超时；未获保存确认 31,173 条 |

四组整个采样期间写入/同步工作池拒绝、字节预算/排队期限拒绝均为 0，异常断连为 0。100/s 两组均逐帧检查序号、载荷、CRC、Yjs 应用，并完成所有客户端最终正文及 PG 原始更新/快照核验，每组含预热保存 60,500 条更新。200/s 两组完成发送与实时接收应用，但未通过归档排空条件，因此没有声称它们完成了最终 PG/所有正文核验。**28,372/31,173 是期限内没有保存确认的正式更新数，不是已证实丢失的更新数，也不是精确查询所得的 PG 缺行数。** 它们已有 Redis 接收确认；失败原因是后台持续落后。

100/s 对照中，亲和的 `syncRounds` 为 60,670，分散为 124,073，减少约 **51.1%**；这是同步轮次，不等于 Redis 命令数、CPU 节约比例或吞吐翻倍。亲和的 p95 并未更低，不能宣称同节点一定更快。200/s 两组的轮次分别为 69,246 / 89,923；处理变慢时每轮可能包含更多更新，不能把轮次降低单独解释为能力提升。

### 持续负载的剩余瓶颈

修复 codec 后，200/s 长测在正式发压/排空采样中没有归档失败计数，仍出现持续积压。亲和组的逐分钟指标如下，排除了上一版“大快照被误判非法”的干扰：

| 时段 | codec 合并平均耗时/批 | SQL save 平均耗时/批 | 实际归档速度 | 时段末待归档数 |
|---|---:|---:|---:|---:|
| 第 1 分钟 | 24.4ms | 25.8ms | 198.5 条/s | 135 |
| 第 5 分钟 | 101.2ms | 40.1ms | 135.4 条/s | 7,535 |
| 第 10 分钟 | 168.8ms | 50.5ms | 94.2 条/s | 33,823 |

`DocumentArchiveServiceImpl.archiveAndPublish()` 每批最多 32 条，都读取整份旧快照，经 HTTP/Base64 传给 codec 做 `mergeUpdates`，把整份新快照写回 SQL；提交后发布水位时又读取快照行。增量和历史越多，重复处理的完整快照越大，同一文档归档还必须串行。这不是逐条在线更新写 SQL，而是**批量归档中的全量快照重写成本**。

分散 200/s 同样积压，采样峰值达 36,727 条；这一对照支持瓶颈主要在两者共有的归档流程，而不是仅由亲和路由产生。200/s 两组没有通过全链路持续处理要求，不能用几十毫秒的实时应用 p95 宣称系统可长期稳定处理该负载。部分进程关闭时仍会记录在途归档被中断的警告；与正式负载中的错误区分，关闭顺序问题本次未改。

### 采用建议与验证边界

**值得采用低复杂度的“软亲和＋提示唤醒”，但不值得现在重构成严格单主或一台应用配一台 PG。** 已验证的价值是减少同一文档在多个节点上的重复同步工作，同时保留共享日志、跨节点连接与故障后的兜底。延迟的主要改善仍来自通知唤醒，并非单靠路由。

下一优先级应是把“批量增量持久化”和“周期性快照合并”解耦，分别设计持久化水位与快照水位，减少全量快照读写；必须同步验证重连恢复与清理边界，不能只把 ACK 提前。其次再考虑水位查询只取必要字段、通知合并等优化。该重构尚未实现，本轮不靠无限队列、关闭校验、弱化持久化确认或暗中改变归档批次来让测试通过。优化后应重跑相同四组长测，再接入真实网关/Nacos 节点发现。

这些是每种场景一轮、顺序执行的 10 分钟开发机测试，不是统计置信区间、数小时耐久认证或生产容量上限。机器为 i7-14650HX / 约 16GiB 内存，Windows 两个应用 JVM、Node 发压器和 WSL Redis/PG/codec 共享资源；100 连接场景发压器平均约 0.78 个 CPU 核、约 1,512MiB RSS。不是 100 个真实浏览器的渲染/光标/完整权限体验测评。主业务分支未合并，通知开关默认仍关闭，生产路由及动态槽迁移仍未实现。

完整数据、每分钟趋势、版本、容器探针与核验摘要存于 `tests/reports/2026-10-19/overload-round-2/`。复核原始数据使用本地 `target/cluster-load/<scope>/`；`archive-overload-results.mjs` 校验测试范围、实际连接分布、清理完成及最终回归时间，输出带 SHA-256 的结果文件。

收尾 `collaboration-service` 回归 **143 项：137 通过、6 跳过、0 失败**；启用真实 Redis/PG/codec、多个 JVM 和亲和故障测试。压测本身、旧闭环 benchmark、MQ 及完整 Core 权限链路等受开关控制的测试未在该回归中运行，具体开关记录在 `plan.json`。另行运行 codec 的 **4 项测试全部通过**及 TypeScript 编译检查；容器实际 HTTP 探针也通过。未重跑 Core/前端完整测试集。

本轮故障回归在 Redis 接收 2 条、PG 归档 0 条时终止节点，验证幸存节点接管、相同更新身份重试去重、节点重入后的跨节点编辑、遗漏提示由轮询补读，最后核对 5 条更新及 PG 快照。探测加重连约 249ms，仅为这一次受控结果，不是 p95 或真实登录/票据链路承诺。全部测试使用隔离 scope 并清理临时数据；原始诊断文件保留用于复核。

## 文档亲和实验（2026-10-19）

以下保留上一轮冻结的短测及失败记录；它们不是本页上方续测的最终结果，不能与修复后的长测混算。

原实验分支：`backend/experiment-document-affinity`，现保留作历史记录；路线已于 2026-10-20 决定纳入日常开发主干。以下保留当时的实验条件与结论，不把旧实验当作新代码验收。没有把应用节点和 PostgreSQL 一一绑定。

### 对照设计与复现

采用 2×2 对照：连接分散/文档亲和 × 100ms 轮询/通知唤醒加轮询兜底。每组独立启动两个 JVM，各 `-Xmx384m`、`-XX:ActiveProcessorCount=4`、4 条写入线程＋4 条同步线程、各队列 16；通知模式额外使用 2 条有界提示处理线程和 1 条订阅线程。不是宣称四组总线程数完全相同。Redis AOF `always`、归档批次 32、权限协议、持久化确认语义不变。

正式矩阵的负载：32 连接/单文档/200 更新每秒；32 连接/8 文档/总计 200 每秒；100 连接/单文档/总计 100 每秒。每组预热 5 秒、测量 20 秒，重复三次并轮换组的运行顺序。每次插入 32 字符，每第四次编辑同时删除该作者文本尾部 8 字符；使用真实 Yjs 增量、WebSocket、Redis、codec、SQL。不是任意复杂富文本、超大文档或真实界面渲染测试。

性能测量由测试入口按 `FNV-1a(documentId) → 4096 个逻辑槽 → 固定节点表` 选定连接地址，之后客户端直连 Java 节点。分散组对同一文档的连接轮流选择节点。**这个 Node 脚本只存在于测试工具中，不是新增的生产后端或已落地的网关。** 用 Java 节点的连接数/房间数指标独立复核实际落点。另有字节透传代理模式，用于真实入口的故障重连验证。静态节点表、250ms TCP 探测不是生产 Nacos 健康发现/路由迁移的替代品。

从本模块目录，在 Windows PowerShell 设置 Java 21 后运行：

```powershell
$env:JAVA_HOME='D:/Corretto/jdk21.0.12_9'
& ../yjs-codec/scripts/run-affinity-experiment.ps1
```

脚本可传 `-Maven`、`-Repository`、`-Node`、`-Repeats`、`-Seconds`、`-Cases`，依赖 WSL 中已启动的 document Redis/PG/codec。低层单次命令使用 `COLLAB_LOAD_TEST=true`、`-Dtest=DocumentClusterLoadTest`、`-Dload.routing=spread|affinity`、`-Dload.wakeup=true|false`、`-Dload.mixed=true`；加 `-Dload.tunnel=true` 测代理转发，加 `-Dload.profile=true` 采样发压端 CPU。`target/affinity-pause` 可让矩阵在下一组开始前停止。

### 口径与可信度

- 比较“发送到**另一个客户端完成 Y.applyUpdate**”的延迟；同节点、跨节点都统计，排除发送者自身。不能把亲和组没有跨节点样本误写成 0ms。
- 成功场景逐帧验证序号、文档 ID、载荷、CRC，核对所有接收端正文，再核对 PG 原始更新数和物化快照。失败场景保留失败，不用部分延迟冒充稳态通过；Maven 流程成功不代表全部档位通过。
- 前期校准发现单进程模拟大量浏览器时，逐帧 `APPLIED` 的原生 `writev` 成为明显发压成本。最终工具用 `net.Socket.cork/uncork` 合并同一事件循环轮次的 TCP 写入，**每条确认帧仍保留**。四组使用相同工具版本；旧校准数据不与正式矩阵混算。单机/单发压进程的上限仍不能当作后端最大容量。
- 固定资源是 JVM 堆、可用处理器、正文工作池等预算相同，不是 CPU 核独占。Windows/WSL/容器/发压器共享一台开发机；身份与 Core 权限为测试替身，未测真实网关、Nacos 故障、MQ 压力、浏览器渲染或 IndexedDB。100 连接不等于 100 个独立身份的完整端到端验收；当前光标名单上限仍为 32。
- 指标保存实际发送延迟、发压计划偏差、工作池拒绝与归档积压。跨轮比较展示每轮 p95 的范围/中位数，而不是伪装成合并样本的 p95 或统计置信区间。

### 原型实现与安全边界

`DOCUMENT_WAKEUP_ENABLED` 默认 `false`。启用后，Redis 追加成功才产生本地提示及异步 Redis Pub/Sub 提示；提示只带文档 ID，不是正文事实来源。`Room.busy/wakePending` 把在途提示合并为待处理标记，后台仍按连续游标读取 Stream。提示重复、丢失或队列满不改变接收确认，原 100ms 轮询继续补读。提示接收不执行 SQL，Netty EventLoop 不执行同步 Redis 操作。

这是“软亲和”，不是“严格单主”：节点故障、旧连接未迁移或节点重回集群时，同一文档仍允许跨节点连接，通过既有共享日志保持一致。没有把 `ownerEpoch=0` 改成租约，也没有实现 fencing、动态槽迁移、生产路由表版本或存储分片。

故障用例 `DocumentAffinityFailureTest` 使用透传入口，特意将后台归档首轮延后 60 秒，在 **Redis 已接收 2 条、PG 已归档 0 条** 时杀死自己创建的 Java 子进程，检查幸存节点重连、重复更新去重、原节点重启后旧/新连接共存、跨节点继续更新和遗漏提示的轮询恢复。最后主动执行检查点，验证 5 条更新的所有接收端正文及 PG 原始行/快照。最新回归的探测加重连约 375ms；不是多轮 p95，也不包含真实票据重新签发。该测试不模拟整台物理机、Redis、PG 或网络分区故障。

详细机器可读结果保存在 `tests/reports/2026-10-19/document-affinity/`；原始日志、CPU profile、合成正文和每秒指标保留在本地 `target/cluster-load/`，不把大体积原始输出提交到 Git。

### 实测结果与决策

正式矩阵冻结在 `16c093a`，不是一边修改工具一边混算。共 **36 个短测场景，34 个通过、2 个失败**。成功场景累计核对 **145,000 条更新（含预热）和 1,768 份客户端文档状态**，并核对各自 PG 增量与快照。下表为每轮“发送→其他客户端应用完成”的 p95 范围，括号为通过轮数；单位 ms，速率为集群总更新数/秒。

| 路由 / 唤醒方式 | 单文档 32 连接 / 200 每秒 | 8 文档 32 连接 / 200 每秒 | 单文档 100 连接 / 100 每秒 |
|---|---:|---:|---:|
| 分散 / 轮询 | 103.4–105.9（3/3） | 109.5–115.8（3/3） | 104.9–197.0（3/3） |
| 亲和 / 轮询 | 108.4–148.8（3/3） | 109.4–113.4（3/3） | 114.7（**1/3**） |
| 分散 / 通知＋轮询 | 10.8–112.7（3/3） | 16.0–37.2（3/3） | 13.4–76.0（3/3） |
| 亲和 / 通知＋轮询 | 13.5–15.4（3/3） | 12.1–15.0（3/3） | 16.2–17.8（3/3） |

这说明主要延迟收益来自**通知打破 100ms 等待**，不能全部归功于路由。亲和组减少了重复的房间同步工作：通知模式下，三个档位的同步批次中位数由 `6502/10075/3955` 降为 `3279/5092/1942`，约减半。这是 `syncRounds` 批次数，不是精确 Redis 命令数、CPU 节约比例或吞吐翻倍证明。通知模式的总批次比纯轮询高，存在“少等待、多读取”的代价；亲和也会将热点写入集中到一个节点，不能保证单篇超热文档的容量更大。

**延长验证未通过，必须与短测一起看：** 另外独立启动的两次“亲和＋通知”测试计划运行 120 秒，但均在 5 秒预热结束前出现 `SERVER_OVERLOADED` / 4503 后停止：

| 场景 | 停止时刻 | 预热发送 / 已接收确认 | 工作池拒绝 | 正式测量 |
|---|---:|---:|---:|---|
| 100 连接 / 单文档 / 100 每秒 | 约 1.63s | 148 / 147 | 1 | 未开始，无有效稳态 p95 |
| 32 连接 / 单文档 / 200 每秒 | 约 0.11s | 23 / 20 | 3 | 未开始，无有效稳态 p95 |

后一场采样捕获到写入等待队列达到 16，前一场一秒一次的队列采样没有捕获瞬时峰值，但拒绝计数存在。证据只足以说明**冷启动/突发场景的写入背压仍未解决**，尚不能确定是 JIT、到达抖动、codec/Redis 长尾还是它们共同造成。没有通过反复重跑只挑成功结果，也没有把尚未确认的部分写成“零丢失”。归档确认通常仍是秒级，路由没有改变 PG 的耐久语义。

收尾 Java 回归 **139 项：133 通过、6 跳过、0 失败**。包含真实依赖、多进程、未归档更新故障恢复和两个通知专项测试；另行执行的压测、codec 探针、旧闭环基准及 MQ/完整权限链路等受开关控制的项目未在该回归中运行。未重复运行整个 Core/前端测试集。部分进程退出时仍出现归档任务遇到 Redis 工厂停止中的日志，属于待整理的关闭顺序问题；不能将其混作稳态错误，也不能宣称已修复。

当时结论是继续原型并先定位预热拒绝，暂不合并默认架构；后续已完成上方写入过载定位与长测，项目所有者在 2026-10-20 决定正式采用软亲和＋提示唤醒。保留这些历史记录以解释决策过程，不把它们视为当前“仍不采用”的指令，也不据此承诺生产容量。严格单主、独立存储分片和强制连接迁移仍不在当前范围。

结果文件：`comparison.json` 是全部正式轮次及实际节点落点/耐久核验；`extended-attempts.json` 保留两次延长失败；`calibration.json` 单独保留 13 次工具校准；`failover-unarchived.json` 是故障恢复；`regression.json` 是逐测试类统计；`manifest.json` 记录源码版本、环境、限制和各文件 SHA-256。

## 第一轮性能优化（2026-10-19）

本轮保留原基线，针对 codec RPC 等待、正文工作池竞争、热点归档小批量三个问题修改实现。没有把 PostgreSQL 放进在线追加链路，也没有跳过 Yjs 校验、序号检查或提前宣布保存成功。

### 实现与配置

1. `YjsCodecClient` 使用 Apache HttpClient 5 的有界连接池（最多 8 条），关闭自动重试、重定向和内容压缩；连接等待/建连/响应读取均设置超时，响应最多 12MiB，Spring 退出时关闭客户端。单独禁用 Feign 的 HC5 自动接入，避免新增依赖意外改变 Core 调用。
2. 追加和 JOIN 初始化改用独立写入池；轮询读取/广播准备继续使用同步池。两池分别默认 4 条线程、16 个排队位置；池满返回 `SERVER_OVERLOADED`，不再误报存储故障，不在 Netty EventLoop 执行重活。**正文工作线程从每节点共 4 条增加为 4+4 条**，性能比较包含这项资源增加，不是等资源纯算法比较。过载仍沿用现有错误帧/4503 关闭及客户端退避，不承诺永不掉线。
3. 归档默认一次最多 32 条、传给 codec/SQL 的增量合计最多 1MiB；允许配置 1–64 条、1–8MiB。实时同步批次仍是 8 条。codec 支持最多 64 条合并，单条 1MiB、累计增量 8MiB、结果快照 8MiB 的上限仍有效。JDBC 开启 `reWriteBatchedInserts`，整批增量和快照在同一事务提交，再发布耐久水位；没有改变保存确认语义。

| 环境变量 | 默认 | 用途 |
|---|---:|---|
| `DOCUMENT_LOG_WRITE_WORKER_COUNT` | 4 | 追加/初始化线程数，范围 1–32 |
| `DOCUMENT_LOG_WRITE_QUEUE_CAPACITY` | 16 | 写入等待任务数，范围 1–128 |
| `DOCUMENT_ARCHIVE_BATCH_SIZE` | 32 | 每次归档候选条数，范围 1–64 |
| `DOCUMENT_ARCHIVE_MAX_BATCH_BYTES` | 1048576 | 每次合并/落库的增量载荷预算，范围 1–8MiB |

这些是启动参数，不是已经接好 Nacos 热更新。Redis XREAD 先按条数取候选，再截取字节预算内的连续前缀：**1MiB 预算不代表整个 Redis 响应或 JVM 总内存上限**，默认 32 条候选最坏可有约 32MiB 载荷（另有对象/复制开销）。大更新场景应调低候选条数，并另做内存压测；不能盲目将线程、条数和字节预算同时调到最大。

独立同端点对照（50 次采样，未同时压测）中，HC5 平均约 1.03ms，原 JDK HTTP 客户端约 46–48ms；这验证了当前 Windows→WSL 路径上的客户端替换收益，**没有据此断言具体是某个 TCP 或 WSL 缺陷**。

### 复测结果

同样的双 JVM、各 384MiB 堆/4 个可用处理器、同机发压、真实 Redis/PG/codec、32 字符追加增量、5 秒预热。下表除标注外正式发压 20 秒，全部数字是 p95；速率是集群总更新数/秒，不是用户数。Redis AOF `appendfsync always`、权限检查规则、同步轮询 100ms 均未放宽。

| 场景 | 接收确认：优化前 → 后 | 跨节点应用：前 → 后 | 保存确认：前 → 后 |
|---|---:|---:|---:|
| 16 连接 / 1 文档 / 50 次每秒 | 56.5 → 8.3ms | 154.0 → 108.9ms | 1.29 → 1.22s |
| 32 / 1 / 100 | 58.7–59.6 → 7.4ms | 153.7–156.2 → 104.9ms | 13.67–15.66 → 1.15s |
| 32 / 1 / 125 | 60.1 → 8.5ms | 151.5 → 101.6ms | 22.36 → 1.14s |
| 32 / 1 / 200 | 原预热失败 → 9.6ms | 原预热失败 → 102.3ms | 原预热失败 → 1.16s |
| 32 / 8 / 200 | 原测试失败 → 8.8ms | 原测试失败 → 116.1ms | 原测试失败 → 1.63s |

原多文档 200 档位紧随失败场景，因此它的优化前结果不用于推算精确容量提升倍数。当前上述五档零错误、无未发送/未确认的正式样本；客户端 Yjs 正文、连续序号、载荷以及 PG 原始增量数/快照物化均核对通过。

额外独立运行热点 200/s，预热 5 秒 + 正式 60 秒：正式 **12,000/12,000** 更新确认，含预热共 **13,000** 条，32 个客户端及 PG 核对通过；接收/跨节点应用/保存确认 p95 为 **9.9ms / 103.7ms / 1.17s**。采样归档积压最高 245 条，无线程池拒绝，停止发送后约 2.46 秒完成排空等待。这是 60 秒补测，不是 10 分钟以上稳定性或生产容量证明。

矩阵的 64 连接 / 8 文档 / 400/s 在约 3.10 秒预热时触发写入池背压（29 次 `SERVER_OVERLOADED` / 4503），未进入正式测量阶段；无可靠 p95，不能声称该档位通过。压测框架允许记录过载结果，**Maven BUILD SUCCESS 不代表每个压测档位成功**。

另启一组 JVM 独立复跑 400/s，这次正式 8,000/8,000 条通过，接收/跨节点应用/保存确认 p95 为 8.5ms / 116.7ms / 1.75s，客户端和 PG 一致；随后在同一组 JVM 新建低负载会话跑 50/s 也通过。两次 400/s 结果一败一成，说明该场景对运行状态/突发压力敏感，尚不能宣称稳定容量。因独立复跑没有实际发生过载，后续低负载只能证明“高负载后仍可服务”，**不能当作过载后自动重连恢复已验收**。

### 验证与仍待优化的地方

- Java 回归 136 项：130 通过、6 项按开关跳过、零失败；包含真实依赖下批量归档/字节边界/序号缺口、读写池隔离、HTTP 不重试不重定向、删除/权限/恢复、独立 JVM 崩溃重启。跳过项包含另行执行的 codec 微测和固定到达负载、旧闭环基准，以及未启用的 MQ/端到端权限演练。codec 两项测试与 TypeScript 构建通过。未改动或重跑整个 Core/前端测试集。
- 在线追加在稳态平均约 3.5–4.9ms，codec 校验约 0.9–1.9ms；但 **codec merge 和 SQL save 在部分档位平均仍约 20–46ms**。本轮通过减少小批次的重复成本改善归档，没有证明所有网络/数据库等待均已消失。下一步应按包大小与 SQL 子步骤继续诊断，而不是直接增加线程。
- 跨节点 p95 仍约 100ms，下一轮可评估“通知唤醒 + Redis Stream 补读 + 定时兜底”；不能只依赖会丢失的通知。
- 400/s 间歇出现的有界写入背压尚待专项定位（突发到达、依赖长尾、排队等待），当前不通过无限队列掩盖。需补过载后的自动重连验收、独立发压机、混合编辑/大文档和更长稳态测试，再确定安全容量。

数字报告保存在 `tests/reports/2026-10-19/optimization-round-1/`，原始日志/采样/合成正文留在本地 `target/cluster-load/`，不上传。随后已在文档亲和实验分支以 `10c646d` 保存本轮优化基线，保留原历史；没有改写开发分支。可以用本节参数复现；额外设置 `-Dload.archive-batch-size=8` 可做批量大小对照，默认 32。

## 多进程负载基线（2026-10-19，优化前）

分支管理：`backend/development` 是日常开发主干；`backend/testing` 是测试执行与结果归档工作分支；`backend/experiment-document-affinity` 保留实验历史。本次以保留提交图的合并接纳实验实现及配套回归源码、证据，避免丢失论证过程；后续测试仍在 testing 上开展，不在本机自动执行。测试分支须先同步开发主干，旧报告只代表其记录的旧版本。

这是一份**当前开发环境的短时基线，不是生产容量承诺**。Windows i7-14650HX / 16GiB，两个独立 JVM（各 `-Xmx384m`、4 个正文工作线程、队列 16），共享 WSL 中的 document Redis、document PostgreSQL 和 codec；发压器也在这台电脑。真实 WebSocket、Redis、SQL、codec；票据和 Core 权限由仅存在于测试 classpath 的实现替代。未经过网关/Nacos 选路/MQ，不含真实浏览器渲染、IndexedDB、重连风暴或大文档压测。

### 方法与口径

- 固定到达速率，不等上一条 ACK 才发下一条；客户端错过发送计划会单独记录。每次修改追加 32 个字符，经真实 Yjs 生成二进制增量，不是 32 字节包。
- 先逐个 JOIN，再预热 5 秒、正式发压 20 秒，停止发送后最多等待 60 秒排空。默认每 3 秒发送心跳和真实 Yjs RelativePosition 光标信息。
- “接收确认”是 `UPDATE_RECEIVED`，只表示进入 Redis；“跨节点应用”从实际发送到另一节点客户端完成 `Y.applyUpdate`；“保存确认”直到原客户端看到覆盖该更新的 `PROGRESS.archivedSeq`，包含后台调度和水位通知延迟，不是单条 SQL 耗时。
- 成功档位逐条检查载荷、CRC、连续序号，核对所有客户端的最终 Yjs 正文，再查询 PostgreSQL 快照及原始更新数量，并通过 codec materialize 复核正文。失败档位立即停止负载，不能据此声称已经验证所有在途数据无丢失。
- 延迟剔除预热；每秒抓取各 JVM 指标，后台低频采样容器资源。发压器同时记录 CPU、事件循环与计划延迟。JVM 内的 codec/mapper 分项计时包装只在测试 classpath 中，仍执行真实请求和 SQL。

### 双节点实测

速率为**整个集群的更新总数/秒**，连接数是 WebSocket 数，不等于独立用户数。p95 表示 95% 的样本不超过该值。

| 连接 / 文档 | 更新/秒 | 接收确认 p95 | 跨节点 Yjs 应用 p95 | 保存确认 p95 | 结论 |
|---|---:|---:|---:|---:|---|
| 16 / 1 | 50 | 56.5ms | 154.0ms | 1.29s | 本轮无错误，发送停止后约 0.7s 排空 |
| 32 / 1 | 75 | 58.2ms | 161.0ms | 8.44s | 同步正常，归档明显积压 |
| 32 / 1 | 100（两轮） | 58.7–59.6ms | 153.7–156.2ms | 13.67–15.66s | 停止发送后仍需约 14–16s 排空 |
| 32 / 1 | 125 | 60.1ms | 151.5ms | 22.36s | 实时接收不等于可持续可靠保存 |
| 32 / 8 | 100 | 89.7ms | 204.5ms | 1.57s | 分散文档归档明显更好，本轮无错误 |
| 32 / 1 | 200（两轮） | — | — | — | 预热不足 1s 已拒绝并关闭连接，未形成稳态样本 |

另外首轮的 32 连接 / 8 文档 / 200 更新每秒、64 连接 / 8 文档 / 400 更新每秒也在预热期拒绝；它们跟在上一失败档位之后，不能当作独立的精确容量边界。过载测试的 JUnit `BUILD SUCCESS` 只表示压测流程及成功档位一致性检查完成，**不是所有速率通过**。

单节点对照：16 连接 / 1 文档 / 50 更新每秒时接收 p95 56.8ms、保存 p95 1.22s；32 连接 / 1 文档 / 100 更新每秒在约 0.78 秒时队列满并拒绝（发送 79 条、观察到 62 条接收确认后停止）。双节点 100/s 能完成实时收发，说明分流有收益，但不能据此宣称归档能力线性扩展。

原始结果目录（本地 `target`，不进入 Git）：

- `target/cluster-load/it-1a9335fb-8de2-4d`：首轮双节点矩阵。
- `target/cluster-load/it-f9e0dec1-e18e-43`：补测 75/100/125/200 与分散文档；含 SQL 分项计时。
- `target/cluster-load/it-928462da-4542-4e`：单节点对照。
- `target/codec-transport-wsl.json`：无负载时 Node 同客户端对照，头/正文一起发送平均 0.88ms，分开发送平均 45.53ms；每组剔除 10 次预热后采样 50 次。
- `target/codec-transport-probe-1792339913586.json`：Java HTTP 版本、地址和 HttpURLConnection 对照，均约 46–48ms。

每个目录保存 `report.json`、`summary.json`、各档位原始 Prometheus 样本、独立 JVM 日志、`durable-checks.json` 和 `cleanup.json`。`report.json` 含合成测试正文；`summary.json` 是便于阅读的数值摘要。

本次归档到 Git 的精简结果位于测试分支 `tests/reports/2026-10-19/`；不包含合成正文、JVM classpath、运行日志或本机配置。完整原始输出仍保留在本地 `target`，不上传。

### 已确认的限制与优化顺序

1. **先定位传输等待。** 追加操作平均约 50ms，其中真实 codec 校验 RPC 平均约 45ms。独立微测中，同一 Node HTTP 客户端将请求头和正文一起发送约 1ms，分开发送约 45ms；改 Java HTTP/1.1、HTTP/2 偏好或 localhost/127.0.0.1 均未消除等待。这证明当前路径对写包方式敏感，不能将 45ms 归因于 Yjs 运算。具体 TCP/WSL 转发环节仍需抓包或同网络命名空间对照；尚未修改机器网络设置。
2. **隔离有界工作池与明确背压。** 追加校验、轮询读取和广播准备共用每节点 4 条线程；200/s 时指标确实记录了队列满和 rejected。`RealtimeTextHandler.contentFailure` 将非业务异常统一包装成 `PERSISTENCE_UNAVAILABLE`，线程池拒绝也因此显示为“存储不可用”并关闭连接。应区分繁忙与依赖故障，结合客户端有界退避；不能靠无限队列、无限线程或提前 ACK 隐藏压力。
3. **优先优化热点归档。** 同一文档依靠行锁串行，最多读取 8 条即合并整份快照并写库。热点负载下 codec merge RPC 约 47ms，mapper `save`（增量批写 + 快照更新）约 46ms；snapshot 查询 / defer 更新平均不足约 1ms。单篇文档增加节点并不能并行提交同一连续水位。建议为归档单独配置 32/64 条候选批量，并限制字节数/时间预算，再测 JDBC 批写及 SQL 分项；不要直接把实时同步的批量上限一起放大。若以后拆分增量落库与快照压缩频率，必须同时设计独立耐久水位和重放规则，不能简单减少快照写入却仍沿用原来的保存确认语义。
4. **随后优化同步延迟。** 当前 100ms 轮询加追加等待解释了约 150ms 的跨节点 p95。可以评估通知唤醒 + Stream 补读 + 定时兜底，但不能把不可靠通知变成唯一数据来源；先解决前两项，再考虑减少轮询间隔。

补测稳态阶段发压器只占约 0.09–0.29 个 CPU 核，计划延迟 p95 约 8–11ms；容器低频样本的 CPU 峰值 Redis 13%、PG 9%、codec 21%（Docker 口径约 100% 为一个逻辑核）。未见 CPU 算力耗尽的证据，当前更像串行等待和有限并发；采样不能排除未捕获的短暂峰值。也没有测到“可支持多少万在线用户”，不要把此基线写成这样的简历数字。

### 复跑

先按下方正文依赖章节启动 WSL `content` 容器。Windows PowerShell 在本模块目录运行，工具路径按本机实际位置调整：

```powershell
$env:JAVA_HOME='D:/Corretto/jdk21.0.12_9'
$env:COLLAB_LOAD_TEST='true'
& 'D:/apache-maven-3.9.12/bin/mvn.cmd' -o '-Dmaven.repo.local=D:/apache-maven-3.9.12/mvn_repo' '-Dtest=DocumentClusterLoadTest' '-Dbenchmark.node=D:/nodejs/node.exe' '-Dload.nodes=2' '-Dload.cases=hot16-50,hot32-100,hot32-200' test
# 将下行的 <scope> 替换成测试结束输出的实际目录名。
& D:/nodejs/node.exe ../yjs-codec/scripts/summarize-load.mjs target/cluster-load/<scope>
```

可用 `-Dload.seconds=60`、`-Dload.warmup-seconds=10` 延长；单节点对照设置 `-Dload.nodes=1`（跨节点延迟自然没有样本）。建议独立运行过载档位以避免上一失败档位的后台残留工作影响比较。参数有范围限制，默认不运行负载测试。scope 随机隔离，仅清理本轮测试数据和自己启动的进程，绝不 FLUSHDB 或删除共享容器卷。`CodecTransportProbeTest` 和 `../yjs-codec/scripts/probe-codec-transport.mjs` 可独立复现传输对照；不要在正式容量测量中同时运行诊断请求。

上述基线轮次只新增压测、诊断工具和文档，未实施生产逻辑优化；后续优化及复测见本页“第一轮性能优化”。旧基线数字不能作为当前版本结果。至少 10 分钟稳定性、大文档及独立发压机验证仍需单独进行。

本轮额外回归：`DocumentProcessClusterTest`（独立 JVM、多文档隔离、进程崩溃恢复）通过，报告在 `target/process-cluster/it-ea733853-f737-4c/report.json`；codec TypeScript 构建、现有并发合并测试及新增脚本语法检查通过。未重复运行整个 Core/前端测试集。本轮压测进程已经退出，隔离测试数据已清理，WSL 业务依赖容器保持运行。

## 运行监控与就绪检查（2026-10-18）

本阶段接入 Actuator + Micrometer/Prometheus 指标。目的不是让监控参与业务判断，而是区分“连接多”“发送慢”“尚未归档”“恢复失败”。不改正文协议、权限规则或重试策略，也不在每次编辑时额外访问数据库。

### 启动和查看

IDEA 的 Run Configuration → Active profiles：在原有配置后加 `observability`。完整本地示例为 `local,realtime-dev,content,mq-dev,observability`；未启用 MQ 的诊断配置不必为了查看指标添加 `mq-dev`。

两台实例的 Environment variables 分别设置（不要把同一个端口给两台进程）：

| 实例 | HTTP | WebSocket | 独立监控端口 |
|---|---|---|---|
| A | `COLLAB_HTTP_PORT=8081` | `REALTIME_PORT=8082` | `COLLAB_MANAGEMENT_PORT=9081` |
| B | `COLLAB_HTTP_PORT=8181` | `REALTIME_PORT=8182` | `COLLAB_MANAGEMENT_PORT=9181` |

重启后在 **Windows PowerShell** 查看 A；B 将 9081 改为 9181：

```powershell
Invoke-RestMethod http://127.0.0.1:9081/actuator/health/readiness
Invoke-RestMethod http://127.0.0.1:9081/actuator/health/liveness
Invoke-RestMethod http://127.0.0.1:9081/actuator/metrics/ccw.document.local.connections
(Invoke-WebRequest http://127.0.0.1:9081/actuator/prometheus).Content
```

`metrics` 是便于人阅读的 JSON；`prometheus` 是供采集程序读取的文本，不是图形面板。启用独立管理端口后，请用管理端口检查 health，而不是旧的 8081。未启用 `observability` 时仍只有原来的 health 端点；不会开放 metrics、env、配置写入等入口。

监控端口固定绑定 `127.0.0.1`，当前未增加认证。**不能直接改成公网监听**；未来接入远端采集，应采用私网/认证代理或安全隧道。WSL Docker 与 Windows 不是同一网络命名空间，不能直接把容器里的 `127.0.0.1:9081` 当成 Windows 的地址。本阶段没有安装或常驻启动 Prometheus/Grafana，也没有修改防火墙。

### 看什么、不能误解成什么

下面使用 Prometheus 导出名；JSON 入口使用点分名，例如 `ccw.document.delivery.lag`。

| 指标 | 含义与边界 |
|---|---|
| `ccw_document_local_connections` / `ccw_document_local_rooms` | 本机已登记的正文连接/文档数，不是独立用户数，也不包含仅握手未加入的连接 |
| `ccw_document_operation_seconds_*` | `operation=append/sync/archive`、`outcome=success/duplicate/failure/rejected` 的次数和耗时；追加含 codec 校验和 Redis，分发按批计数，归档含空轮次；不是浏览器端到端延迟 |
| `ccw_document_appended_bytes_total` / `ccw_document_archived_updates_total` | 本节点 Redis 新接收字节（排除重复）/ SQL 已提交增量条数；前者不代表已持久化。后者不因水位发布失败而撤销，重试不重复累加 |
| `ccw_document_delivery_lag` / `ccw_document_archive_lag` | 本机在线文档最近采样的“head−发送游标”和“head−归档水位”；发送游标不是浏览器 APPLIED。无在线文档是 0，不代表全库没有未归档正文 |
| `ccw_document_watermark_age_seconds` | 本机最旧水位样本的年龄；读不到 Redis 时会增长，要与积压一起看，不能把旧积压值当成实时值 |
| `ccw_document_worker_active/queued/queue_capacity/rejected_total`、`ccw_document_sync_inflight` | 正文/Presence 独立线程池的占用、排队、拒绝与在途批次；拒绝仍抛异常，不在 Netty 线程里执行重活 |
| `ccw_document_archive_fallbacks_total` | Redis 历史补读转向 PG 的次数；次数增加可能只是 Redis 已裁剪，不必直接认定数据丢失 |
| `ccw_document_store_recovery_tasks{status=...}` | 当前 scope 的共享恢复任务记录，包含保留的终态历史。`degraded` 是历史降级记录，不等于此刻文档不能编辑；`failed` 表示仍需人工处理的终态 |
| `ccw_document_store_recovery_oldest_seconds`、`ccw_document_store_cleanup_pending`、`ccw_document_store_notifications_pending` | 最老待恢复任务年龄、待正文清理数、待通知数；聊天通知还没有投递实现，不能把 pending 当成已提醒用户 |
| `ccw_document_store_sample_success/age_seconds/failures_total` | SQL 采样是否成功、上次成功样本年龄、失败次数；第一次成功前任务值是 NaN，不是假 0 |

计数器随进程重启归零，用 `rate()` 看速率；共享任务从 PG 重新读取，不依赖 JVM 计数。所有业务标签限定为固定枚举，公共标签只有服务名和配置的 scope；不把 documentId、userId、邮箱、票据、正文和异常文本作为标签。

实时计量只更新内存；水位指标复用原有轮询结果。只有 `observability + content` 才启动任务采样：默认每实例 30 秒一条只读聚合 SQL、查询超时 2 秒、最多一个采样在途。`DOCUMENT_METRICS_SAMPLE_INTERVAL_MS` 可在启动时设为 5000–300000；不是 Nacos 热更新。查询使用现有连接池，需把这点低频开销计入容量评估。失败保留旧数据并置 `sample_success=0`；抓取端点不查 Redis/SQL。

### 集群聚合示例

以下 PromQL 供后续采集平台使用；本次只验收指标导出，没有部署告警通知平台。Prometheus 抓取目标应分别指向两个实例的管理地址，并保持 `scope` 相同。不同部署需要额外用采集端标签隔离。

```promql
# 集群正文连接可以相加；不是独立用户数。
sum by (application, scope) (ccw_document_local_connections)

# 新接收追加请求速率，不含幂等重放；不是每秒新增字符数。
sum by (application, scope) (rate(ccw_document_operation_seconds_count{operation="append",outcome="success"}[5m]))

# 服务端追加耗时 p95；保留 scope 和直方图桶边界 le。
histogram_quantile(0.95, sum by (application, scope, le) (rate(ccw_document_operation_seconds_bucket{operation="append",outcome="success"}[5m])))

# 同一批恢复任务会被每台机器采到，必须去重聚合，不能 sum。
# 先筛掉失败/陈旧样本；没有新鲜样本时不应将空结果填成 0。
max by (application, scope, status) (
  ccw_document_store_recovery_tasks
  and on (job, instance, application, scope) (ccw_document_store_sample_success == 1)
  and on (job, instance, application, scope) (ccw_document_store_sample_age_seconds < 90)
)
```

`archive_lag` 只覆盖本机在线文档，同一文档可能在多台机器重复出现；也不能相加宣称是集群“未落库总条数”。本阶段没有做每个文档一条监控时序，避免文档增长撑爆监控系统。

### 就绪不等于所有依赖都正常

- `health/liveness`：进程自身是否存活，不因共享 PG/Redis 故障要求所有实例重启。
- `health/readiness`：Spring 接受流量且本机 Netty 监听仍活跃。关闭 Netty 后为 HTTP 503；这不是完整的“可以成功编辑”探针，也不会自动修改 Nacos 的健康状态。
- 共享依赖异常由操作失败、积压、样本新鲜度体现；保留之前的断线草稿和有限恢复行为。正常写入不会为了监控查询权限或任务表。

实现位置集中在 `monitoring/DocumentMetrics`（内存计量）、`DocumentStoreMetrics`（后台样本）和 `RealtimeListenerHealthIndicator`（监听检查）。未增加业务 DTO、缓存服务或数据库表。

本阶段验收：2026-10-18 collaboration Maven test 共 130 项，125 通过、5 项可选演练按开关跳过，零失败。新增 11 项全部通过，包含真实 PG/Redis/codec 的归档提交/水位发布失败、重复请求不重复计数、采样故障保留旧值，以及真实 Spring HTTP 独立监控端口、Netty 停止后的 readiness/liveness 区分。既有协作/Presence/删除/恢复集成测试一并回归；本次未改前端与 core，未重跑它们，也未进行生产容量压测。

参考：[Spring Boot 监控端口与地址](https://docs.spring.io/spring-boot/reference/actuator/monitoring.html)、[Actuator 端点与探针](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html)、[Micrometer Gauge](https://docs.micrometer.io/micrometer/reference/concepts/gauges.html)。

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
读取循环保存成功游标后才开始下一轮，失败保留旧游标并退避。有积压时，一轮按序连续读取最多 8 批，在批次之间检查 50ms 预算，只追赶本轮采样的 head，避免热点文档无限占用工作线程。批次名额先释放再完成对外 Future，允许安全地连续启动下一批。新加入者从 PG 快照水位加入，必要时回退本机读取游标；已有连接按 lastSent 跳过重复更新。Redis 已裁剪的历史从独立 PG 原始更新表补读；实时正常读取不访问 SQL。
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

Redis 仅保留最近至少 128 条已归档更新，未归档内容不裁剪；幂等身份继续保留。未删除文档的 PG 原始更新当前不自动过期。head 缺失时，在 PG 文档行锁下重建最近日志和完整去重记录，最后发布新的 generation/head；旧连接代次失效。只丢一部分 Redis key、或恢复了比 PG 更旧的 Redis 备份时采取失败关闭，不擅自覆盖在线数据。

### 文件删除、连接失效与正文清理（2026-10-18）

1. Core 的删除接口与返回结构不变。`DocumentMapper.deleteSubtree` 用一条数据修改 CTE 删除子树，并从 DELETE RETURNING 的真实结果批量插入 DOCUMENT_DELETED Outbox；只为 DOCUMENT 节点发事件，文件夹本身没有正文。删除和事件同事务，任一步失败均回滚。V006 为现有 Outbox 增加 document_id，并约束文档事件与成员事件的字段不能混用。
2. 复用原 Outbox 领取、重试、Publisher 和 permission-events Topic。文档事件正文为 `{eventId,eventType:"DOCUMENT_DELETED",workspaceId,documentId,createdAt}`，不带 userId/version。各固定节点继续使用独立、稳定的消费组。
3. 消费端在工作线程中锁定独立 PG 的 document_state 行，提交 deleted=true。随后 Lua 原子设置 generation=DELETED，并 UNLINK updates/head/dedup/archived。追加 Lua 检查同一个 generation key，禁写生效后的旧更新会被拒绝，无需逐次查询 Core 或 PG。
4. 在 Channel 的 EventLoop 发送 DOCUMENT_NOT_ACCESSIBLE、以 4403 关闭本机目标文档连接。消费成功确认等待这些关闭动作完成，但不等待大批历史正文清理。其他节点也会收到 MQ；现有正文轮询还会识别共享 DELETED 标记关闭本机连接。未打开目标文档的连接不受影响。
5. 后台每轮最多扫描 32 个待清理文档，每个文档默认删除 256 条 PG 原始增量。使用同一文档行锁和 SKIP LOCKED，避免多个实例重复抢清理。删完后将快照置为 Yjs 空更新、cleanup_completed=true。重启从 PG 的 deleted && !cleanup_completed 继续；失败保留任务，重复消息不会重置已完成状态。
6. 保留 PG deleted 行与 Redis generation=DELETED 的最小墓碑，文档 ID 不复用。初始化与归档在同一 PG 行锁下检查 deleted，防止晚到恢复/归档把正文写回来。常规清理不得删除墓碑。Redis 丢失后，PG 墓碑仍会阻止旧 JOIN 初始化。

一致性边界：这是最终一致性，不是跨服务原子删除。Core 提交到 Redis 禁写之间存在异步窗口；禁写生效前已经在途的数据可能完成发送。Redis 禁写完成后不再接受新追加。Broker 确认并不代表每个节点消费完毕；若消息进入死信须人工排查重放，不能承诺永久故障下自动完成。正文清理包括当前 Redis 日志、PG 增量和 Yjs 快照，不涉及尚未实现的 OSS 附件、备份介质或用户浏览器的本地副本。浏览器待发送记录不因删除通知被自动丢弃，仍可导出未保存文本。

启用这条链路：Core profiles=`local,mq-dev`；collaboration profiles=`local,realtime-dev,content,mq-dev`，并为 A/B 分别配置不同且重启复用的 `COLLAB_INSTANCE_ID`（例如 a/b；消费组由此生成，见 application-mq-dev.properties）。两端 Topic 必须同为 permission-events。只启用 content 不启动 MQ 无法收到 Core 删除通知；只启用 MQ 不启用 content 会拒绝确认删除事件。

配置：`DOCUMENT_CLEANUP_INTERVAL_MS=1000`、`DOCUMENT_CLEANUP_BATCH_SIZE=256`，对应 `app.document-log.cleanup-interval-ms/cleanup-batch-size`。当前为启动配置，不支持 Nacos 热更新。每批完成后推迟同一文档下次扫描，避免一个大文档独占清理线程。

测试：`DocumentDeletionIntegrationTest` 真实双 Netty 节点 + Redis/PG/codec，覆盖跨节点关闭、不影响其他文档、在途更新被拒绝、恢复与删除竞态、Redis 失败后持久化重试、分批/重复清理和 Redis 丢失后不复活。启用 COLLAB_CONTENT_IT=true；真实 MQ 测试还需设置 PERMISSION_MQ_TEST_ENDPOINTS/TOPIC/GROUP_A/GROUP_B，Topic 和两个组均必须使用 ccw_permission_test_ 前缀的独立测试资源，不能用开发业务 Topic。

本次验证：Core 回归 254 项，230 通过、24 项未启用的环境测试跳过；collaboration 回归 99 项，94 通过、5 项跳过。另行启用真实 MQ 的删除/消费校验定向测试 11 项全部通过（其中删除集成 5 项），包括两个独立消费组收到同一个删除事件及重复消息，后台清理完成且其他文档继续编辑。本机 Core 数据库已迁移到 V006；正文库新增字段已同步。未做页面联调、生产压测或历史备份擦除。

### 在线协作者、光标与心跳（2026-10-18）

`content` profile 现在同时启用 Presence。无需新增数据库、MQ Topic 或 TS 依赖；复用正文 Redis，但用独立 key 和 2 线程/32 队列的 worker，不在 Netty EventLoop 做 Redis I/O，也不占正文同步 worker。

- 完成 SYNC_READY 后注册在线状态。按服务端生成的 connectionId 区分连接，而非 userId 或 clientInstanceId，避免同账号多标签页/重连互相覆盖。用户 ID 只取握手票据；前端不能自填身份或替别人发状态。
- 客户端发送 `PRESENCE_UPDATE {anchor,head}`，两者为 Yjs RelativePosition 的 Base64，失焦为 null/null。单段最多 256 字符、只接受这两个字段，三次格式错误关闭 4400。服务端最多每连接每 100ms 接纳一次位置更新，其余丢弃；客户端每 3 秒重发最新值，瞬时光标包不保证逐条送达。
- 服务只保留每连接最新 DTO，默认每 500ms 按文档合并本机状态，通过 Lua 原子续租/删离线记录/读共享快照，再向本机连接发送 PRESENCE_SNAPSHOT。中间光标无需可靠日志、SQL 或 RocketMQ；正文仍走原来的可靠链路。
- Redis key 统一由 DocumentUpdateLogKeys 拼接：`:presence:members` Hash 保存最新状态，`:presence:expires` Sorted Set 保存 Redis TIME 计算的租约截止时间。两者和 generation 处于同一 hash slot。租约默认 15 秒，整体 key TTL 为租约的两倍；有接收节点时过期成员在下轮扫描被移除，所有节点消失后 key 自行过期。
- 每文档最多展示 32 个连接，达到上限返回 capacityReached；不会为此禁止更多用户编辑，但超额连接可能不出现在列表。快照大小受人数和位置长度双重限制。本机每文档最多一个 Redis 请求在途，每连接最多一个待派送任务；EventLoop 慢时只派送最新快照。
- LEAVE、断线、权限撤销会移除在线记录；在途续租晚于注销时，下一轮仍会执行保留的删除请求。节点崩溃不依赖离线通知，以租约过期清理。文档删除同时 UNLINK Presence key，Lua 检查 generation，旧代次请求不能复活状态，也不能删除新代次在线列表。
- HELLO 提供 heartbeatIntervalMs（默认 10000）和 heartbeatTimeoutMs（默认 30000）。浏览器 JOIN 后自动 PING；合法控制/正文消息刷新服务端活跃时间。服务端周期检查超时并关闭 4408/HEARTBEAT_TIMEOUT，实际关闭可能晚一个检查周期；浏览器发现服务端沉默也断开并保留未归档日志，仍由用户点击重连。
- 在线状态单独调用失败时发送 available=false，前端明确显示“状态暂不可用”，不伪装成“没有其他人”，恢复后自动刷新。它与正文共用 Redis 实例，整个 Redis 故障仍会影响正文，独立线程池不等于存储高可用。

前端已显示在线连接、当前连接标记、按用户稳定分配的颜色、光标位置/选区范围；位置使用 [Yjs RelativePosition](https://docs.yjs.dev/api/relative-positions)，在别人插入字符后重新解析，未知依赖到达后再解析，畸形位置不影响正文。**当前是成员列表中的位置展示，尚未做编辑器内的彩色插入光标/选区覆盖层，也未做昵称头像。** 使用自定义 Presence JSON 协议，并非 y-protocols awareness 二进制互通实现；[Yjs 文档允许自定义 provider 采用这种方式](https://docs.yjs.dev/api/about-awareness)。

配置：DOCUMENT_PRESENCE_INTERVAL_MS=500、DOCUMENT_PRESENCE_LEASE_MS=15000、REALTIME_HEARTBEAT_TIMEOUT_MS=30000。启动时读取，暂不支持热更新。位置不进入 IndexedDB，断开会清空远端列表；没有收到新快照超过租约时，前端显示状态未知。后台标签页/设备休眠导致心跳延迟时可能被安全断开，不能据此丢弃未保存正文。

测试在 DocumentPresenceIntegrationTest，使用随机 scope 的真实 Redis/PG/codec、两个 Netty 节点，Core 鉴权为替身；覆盖跨节点/跨文档、多标签页、只读成员、恶意状态、心跳、停止续租、在途注销、Presence 单独故障恢复、删除及代次变化。前端覆盖相对位置随插入移动、依赖晚到、畸形数据、节流、不落本地日志与心跳。未进行页面手工联调或生产容量压测。

本批验证：collaboration 完整回归 109 项中 104 通过、5 项未启用的可选测试跳过，新增 10 项 Presence 集成均通过；前端 32 项测试和 TypeScript/Vite 生产构建通过。未修改 Core 业务与数据库表，本批未重跑 Core；此前删除阶段的测试记录见上节。不将停止续租的租约演练称为完整基础设施高可用测试。

### 有限恢复与用户草稿保护（2026-10-18）

本节补充此前“缺口要求重连”的边界：新增共享 PostgreSQL 恢复任务、有限尝试和显式有损回退，不是假装缺失序号成功。参考 [Yjs 离线持久化](https://docs.yjs.dev/getting-started/allowing-offline-editing) 的本地保留原则及 [Figma 的日志/检查点恢复实践](https://www.figma.com/blog/making-multiplayer-more-reliable/)，不代表复制其架构或已达到其可靠性。

1. 分发发现 Redis/PG 都补不到的缺口，或归档发现缺口/head 缺失时，创建 `collaboration.document_recovery`。所有实例共享任务，不逐台查询同一存储。普通归档候选查询排除 PENDING/REBUILDING/FAILED 文档，避免坏文档占满前 32 个名额。
2. 每阶段默认最多 3 次，间隔默认 2000ms；配置 `DOCUMENT_RECOVERY_MAX_ATTEMPTS`、`DOCUMENT_RECOVERY_RETRY_MS` 启动读取。PENDING 有限检查，恢复源正常则 RESOLVED。确认缺口仍存在则验证 PG 快照准备回退；网络不可达等不能证明日志损坏的错误，达到上限置 FAILED，不自动回退。
3. 持有 PG 文档行锁，保存基线编号/二进制快照到任务。Redis Lua 将原 updates/head/dedup/archived 重命名到同 hash slot 的 `:recovery:<UUID>:<suffix>`，保存原 generation，再禁止旧代次追加。隔离 key 不自动过期，不是删除旧数据；证据仍在同一 Redis，并不构成不同故障域的备份。
4. PG 提交 recovery_id 和 REBUILDING 后，重建基线日志/去重信息，发布新 Redis generation，任务最终 DEGRADED。发布回执丢失时，重启识别已发布基线，不重复隔离。归档、恢复和删除通过同一 PG 文档行锁协调；已删除文档取消任务，不复活。重建也独立限次，最终失败为 FAILED。基础设施完全不可用时不能保证立即恢复共享写入；依赖/事务有超时，失败文档不阻塞其他文档的正常归档队列。
5. 当前回退到**最后已提交快照**，不自动挽救缺口后全部尾记录。未归档尾记录可能不再出现在新正文，Redis 证据及本地草稿保留。PG 快照/历史本身损坏时 FAILED 交人工处理，不从任意浏览器选择权威全文。尚未实现向浏览器征集完整 CRDT 状态的恢复协议。
6. `SNAPSHOT_BEGIN.recoveryId` 初始为 `"0"`，每次有损回退变为 UUID。新前端 JOIN 声明 `recoveryAware:true`；回退过的文档拒绝不支持的旧客户端，关闭 4406 并要求刷新。**部署须协调更新全部 collaboration 节点和前端，不混用不认识 recovery_id 的旧节点。** 正文格式/线协议版本未变。
7. 已同步且获编辑权限的文档网络中断后可继续写本地 Yjs/IndexedDB，界面明确“本地草稿，暂未确认云端保存”。自动重连 3 次，退避 1.5/4/10 秒，每次申请新 ticket，之后保留手动入口。明确撤权/删除/只读/认证失效不自动恢复写权限。首次打开仍需成功授权同步，未做离线冷启动/PWA。
8. IndexedDB v2 保留 updates，增加按用户/文档隔离的 checkpoints/drafts。恢复标识变化时，先持久化旧可见正文、完整 CRDT 和原始待发增量，再移出活跃发送队列，才应用新快照。备份失败停止切换、不清空原 outbox。草稿可查看/复制/导出；不自动重放旧代次增量，不用整篇草稿覆盖别人新编辑。本地保存失败暂停编辑、提示先导出；未归档内容有离页提醒。
9. DEGRADED/FAILED 任务保留 `notification_pending=true`，ChatService 投递 TODO 使用 recovery_id 幂等。聊天服务未实现，**尚未发送聊天通知**；当前前端直接展示恢复标识变化/恢复中提示。终态不无限重试，人工重开前需检查证据。恢复证据和草稿的容量/保留管理尚未产品化，需要监控存储。

旧业务体验检查：Core 查询缓存已支持 Redis 故障回源（不把故障当成有权限）；登录刷新合并、401 只重试一次，临时 5xx 不清除已有会话；文件操作失败保留弹窗输入，不盲目重放创建/移动/删除。本次统一 HTTP 请求增加 12 秒超时（含响应读取），解除无限 busy，并提示修改结果不确定时先刷新核对；修正文件页面“正文未接入”的过时说明。未改 Core 业务，不把代码审查当成所有业务的故障演练。

验证：`DocumentRecoveryIntegrationTest` 使用随机 scope 的真实 Redis/PG/codec 和双 Netty 节点；覆盖限次回退、证据保留、共享领取、后台自动恢复、正常文档继续运行、发布前/后故障重启、删除、旧客户端拒绝及 FAILED 退出归档队列。前端覆盖断线编辑、恢复不重放、备份失败保留、账户隔离、撤权、限次重连和 HTTP 超时。无业务数据回退、无页面手工联调或生产压测。

本批最终验证：collaboration 共 119 项，114 通过、5 项可选环境测试跳过，0 失败；其中新恢复集成 10 项全部通过。前端 42 项全部通过，TypeScript/Vite 构建通过。测试启动已幂等增加正文库恢复任务表/字段，未变更 Core 表。本批没有重新运行 Core 回归，也没有提交或推送 Git。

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
- 每次重连重新加载完整快照并追赶；暂未使用 Yjs state-vector 差量快照。已实现 Presence 和相对位置同步；未做富文本编辑器、编辑器内彩色光标覆盖层、美化、文件附件和对象存储。
- 归档轮询参数来自配置文件，当前没有 Nacos Config 动态刷新。

### 测试

单元和原有回归：在服务目录执行 `mvn test`。真实存储集成需先启动上述三个容器，再设置 `COLLAB_CONTENT_IT=true`、`COLLAB_LOG_TEST_REDIS_ADDRESS=redis://localhost:16380`、`COLLAB_LOG_TEST_REDIS_PASSWORD=123456` 执行 `mvn test`。集成测试使用随机 scope，清理仅作用于该 scope；不运行 FLUSHDB，不删除 Docker volume。

`DocumentContentClusterTest` 启动两个真实 Netty 实例，连接真实 Redis、PG 和 TS codec，Core 权限使用受控替身；另检查 Spring 正文配置和定时归档。前端 `npm test` 覆盖待发送日志、重连、重复与缺口处理；codec 目录 `npm test` 验证合并并保留乱序依赖。这些不等于生产压力测试。

2026-10-17 验证记录：后端完整回归 86 项中 77 通过、9 项旧环境集成测试按开关跳过；随后补充的水位竞态回归和 7 项正文集成测试均通过。前端 24 项通过，codec 合并/校验测试通过，Java/前端/TS 编译通过。没有进行页面手工联调或容量压测。

已引入 Spring Data Redis、Nacos Discovery、OpenFeign、LoadBalancer、RocketMQ 官方 Java SDK 5.2.2，以及独立归档使用的 JDBC/Hikari/PostgreSQL。`local` profile 的票据 Redis 仍为 localhost:16379，Nacos 为 localhost:18848；正文存储不替换它。JOIN 通过 Feign 查询 Core 的权限接口，不依赖 Core JAR、不直接读其数据库。默认不启用正文数据源；`content` profile 才创建独立 PG/Redis 连接。

### 可重复的双节点性能基线

`DocumentContentClusterTest#repeatableTwoNodePerformanceBaseline` 是显式开启的诊断工具，默认不执行。它复用两个真实 Netty 节点及真实 Redis/PG/codec，以随机 scope 隔离数据，结束只清理该 scope。需先按上文启动 content 容器，并在 `backend/services/yjs-codec` 执行一次 `npm ci`，本机 Node 须在 PATH 中。

在 `backend/services/collaboration-service` 的 PowerShell 中运行（JDK 21）：

```powershell
$env:COLLAB_CONTENT_IT='true'
$env:COLLAB_CONTENT_BENCHMARK='true'
.\mvnw.cmd '-Dtest=DocumentContentClusterTest#repeatableTwoNodePerformanceBaseline' test
# 可选：8 个连接、每人 40 次编辑；不要将该工具当成无限制压测器。
.\mvnw.cmd '-Dtest=DocumentContentClusterTest#repeatableTwoNodePerformanceBaseline' '-Dbenchmark.clients=8' '-Dbenchmark.edits=40' test
# 跑完关闭此开关，避免之后的常规回归意外带上基线负载。
Remove-Item Env:COLLAB_CONTENT_BENCHMARK
```

可调参数：`benchmark.clients` 默认 4（2..8），`benchmark.edits` 默认 20（1..200），`benchmark.chars` 默认 32（16..1024），`benchmark.pause-ms` 默认 20（0..1000）。每个连接收到上一条 UPDATE_RECEIVED 后，停顿指定毫秒，再发送下一条；这是**闭环负载**，不是固定到达速率。Node 路径可由 `-Dbenchmark.node=绝对路径` 覆盖。节点按默认 100ms 轮询并有界追赶；归档使用真实后台调度，空闲文档 1000ms、有积压文档 100ms 后可再次领取，每文档每轮最多 8 批/250ms（预算在批次间检查）。

生产代码的对应参数也集中在 application.properties：`DOCUMENT_LOG_SYNC_MAX_BATCHES`（默认 8）、`DOCUMENT_LOG_SYNC_ROUND_BUDGET_MS`（默认 50）、`DOCUMENT_ARCHIVE_CATCHUP_INTERVAL_MS`（默认 100，必须不大于正常归档周期）。有积压时加快重访意味着 due 查询频率提高到默认每 100ms 一次；空闲文档仍由数据库 next_archive_at 限制访问频率。当前是启动时配置，不宣称 Nacos 动态刷新。

报告写入 `target/performance-baseline.json`（自动忽略，不提交到 Git），包含配置、环境、状态和 p50/p95/p99/max：

- `receiptLatencyMs`：准备发送到收到 UPDATE_RECEIVED，表示 Redis 接收，不表示最终保存。
- `crossNodeDeliveryLatencyMs`：准备发送到另一节点上的 Java WebSocket 客户端收到完整消息，**不包含浏览器 Yjs 应用/页面渲染**。
- `durableNotificationLatencyMs`：准备发送到发送者收到覆盖该更新的 PROGRESS.archivedSeq，包含后台调度与通知延迟，不是纯 SQL 耗时。
- `acceptedUpdatesPerSecond`：本次闭环负载实际获得的接收吞吐，不是系统最大 QPS。

负载在计时前由真正的 Yjs 生成非空、连续的文本编辑，每个连接有自己的 CRDT 身份，不循环发送同一份空更新。验收检查所有接收者完整连续的 serverSeq、每个载荷及 CRC、PG 增量条数、最终快照还原后的完整文本。失败时测试报错，报告标为 FAILED；只有 PASSED 可作为成功记录，RUNNING 表示未完成。

测量边界：两个节点和客户端处于同一 JVM、共用测试存储客户端；Core 权限/票据使用受控替身，未覆盖网关、注册发现、MQ 压力；单文档且不剔除 JIT/首次请求开销。不能据此宣称生产多机容量或 SLA。下一阶段才是独立 JVM/多文档/开放到达速率及故障负载。

2026-10-17 本机实测（Windows 11、Java 21.0.12.1、24 个逻辑处理器；同一组 8 个连接 × 40 次编辑，每次 32 字符，收到回执后停顿 20ms）：

| 指标 | 优化前单次运行 | 有界追赶优化后单次运行 |
|---|---:|---:|
| 接收回执 p95 | 58.6ms | 60.0ms |
| 跨节点送达 p95 | 1228.5ms | 153.1ms |
| 最终保存通知 p95 | 11397.6ms | 2400.6ms |
| 本轮实际接收速率 | 101.4 更新/秒 | 101.5 更新/秒 |

两次均校验 320 条归档、2560 次完整有序投递、10240 字符最终正文。该对照用于定位每轮 8 条/100ms 分发与归档重访等待造成的积压，**不是多次统计实验，更不是容量上限或生产性能承诺**。优化没有将归档移入逐条编辑热路径，也没有取消同步/归档批数及时间预算。

优化后验证：协作服务完整回归 92 项，82 通过、10 按开关跳过（9 项已有外部环境测试 + 本节独立运行的基线），0 失败；另行运行的 8 连接基线及 6 项追赶/批次定向测试全部通过。未重跑未修改的 Core/前端测试，未做页面联调。

### 独立 JVM、多文档与节点崩溃演练

`DocumentProcessClusterTest` 进一步启动两个独立 Spring Boot/Netty JVM，两个节点分别创建连接池、Redis 客户端、分发线程池和归档调度器；测试进程只扮演客户端与结果检查器。服务仍部署在同一台 Windows 机器，Redis/PG/codec 是 WSL 中已有的 content 容器。

在服务目录执行（先按前文启动 content 容器，并在 yjs-codec 执行 `npm ci`）：

```powershell
$env:COLLAB_PROCESS_IT='true'
.\mvnw.cmd '-Dtest=DocumentProcessClusterTest' test
Remove-Item Env:COLLAB_PROCESS_IT
```

演练固定为 4 篇文档、每篇 2 个写入者，初始共 8 个连接。第一阶段一个较活跃文档每人写 20 次、另外三篇每人写 5 次；文档内容带不同标识，检查载荷、文档 ID 和连续序号。随后只强制结束测试自身创建的节点 A 子进程，B 继续写入；原 A 客户端保持幂等身份换连 B，检查快照补同步并重发最后一条已收到回执的更新，必须返回 DUPLICATE 且不增加日志序号。最终每篇各 80 条更新，再启动新的 A JVM，验证它能从存储加载完整快照。

验收同时检查 PG 归档正文，以及客户端实际收到的快照 + 增量合并后的正文；不是只检查“收到过某个最新序号”。初始阶段按文档记录跨节点送达分布，低频文档样本少，不用于作出 p95 SLA 承诺。

报告、每个子进程日志和 Java 参数文件保存在 `target/process-cluster/<随机 scope>/`；`report.json` 包含 PID、阶段、结果和 `cleanupCompleted`。仅当 status=PASSED 且 cleanupCompleted=true 时视为完整通过。测试结束先停止自己创建的子进程，再清理自身 scope 的 Redis/PG 数据；不调用 FLUSHDB、不删除 volume、不结束其他 Java 服务。子进程仍存活时保留测试数据并报清理失败。

边界：子进程 JVM 使用 384MiB 最大堆、4 个可用逻辑处理器；Core 权限和票据为测试专用替身，入口只存在于 `src/test`，不会打进应用 JAR。未覆盖真实登录/网关/注册发现/MQ 的负载，也没有模拟存储宕机、跨主机网络分区，或任意未收到回执的请求在断线瞬间是否已入库。客户端重连由测试主动触发，不代表已实现生产网关自动切换。本轮没有做页面测试。

2026-10-17 验证：独立演练及完整回归中的再次演练均通过，320 条编辑归档、10240 字符最终正文一致，四个原 A 客户端重连 B 后重放均去重，重启节点读取快照成功，子进程与隔离测试数据清理成功。完整协作服务回归 93 项中 83 通过、10 按开关跳过、0 失败；codec 测试与 TypeScript 编译通过。第二次演练初始阶段的跨节点送达 p95：活跃文档约 154ms，三个低频文档约 144–147ms；低频每篇只有 10 个样本，这只是小负载下未观察到明显积压，不能证明高负载公平性或最大吞吐。

## MQ 消费端第一步：接收和解析（2026-10-06，历史学习记录）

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

同步 Redis 查询与 JOIN 内部 HTTP 验权在独立 authWorkers 执行（4 线程，每个执行器队列上限 64），不阻塞 I/O 线程；队列满拒绝，不匿名降级。握手成功后移除验票处理器与握手读超时，消息解析/注册/断线清理在该连接的 EventLoop 执行。持续撤权、应用级心跳和 Presence 合并现已实现；全局连接数/总字节速率限制与生产级背压尚未完成。`StringRedisTemplate` 由 Spring Boot 自动配置，不需要 Redisson 锁。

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
