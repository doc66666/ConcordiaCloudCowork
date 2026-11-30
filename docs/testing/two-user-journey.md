# 两人全链路功能验收

范围：2026-10-23 当前工作树，两个临时账号；不是高并发测试，也不是整套产品的生产验收。

## 本地执行结果

恢复通知补齐后复验（2026-10-23）：运行 `7bd19af502d0`，**14/14 场景通过，清理错误 0**。在原有 11 项基础上新增：真实冷恢复 DEGRADED 卡片；注入一个隔离的 FAILED 终态后暂停 Chat，验证 Core 耐久接手、保留失败记录并在 Chat 重启后补发；模拟两段确认丢失和过期领取租约，验证同一 recoveryId 只留一个 inbox/一张卡片/不多占消息序号，以及错误凭据、非法状态、同 ID 不同内容被拒绝。原有成员移除场景再次确认群聊（包含恢复卡片）被拒绝读取。

本轮新增/调整的 Java 定向测试 7/7、前端 67/67、Rust 单元测试 3/3，Java 打包及前端构建通过。Rust 独立 `postgres_http_contract` 本轮未执行（默认 ignored）；真实 Chat PostgreSQL/HTTP 由上述全链路脚本覆盖。FAILED 为终态通知故障注入，不声称验证了新的恢复算法；DEGRADED 使用真实冷恢复。仍只有一个 Collaboration 实例，过期租约接管是故障注入而非多节点压测，也没有浏览器视觉验收。

原始报告及脱敏日志：`backend/services/yjs-codec/target/user-journey-7bd19af502d0/summary.json`；报告记录执行时未提交工作树和实际 JAR/EXE/驱动脚本 hash。结果单独归档到 `backend/testing-recovery-notifications-20261023`，固定提交见[测试索引](README.md)。归档不等于针对新提交重新执行测试，也不覆盖旧记录。

成员页面接入后复验（2026-10-23）：运行 `307e58d7d1e2`，11/11 场景通过，清理错误 0；新增真实成员列表、禁止变更所有者、编辑者不能移除所有者、降级后的列表角色及移除后的列表验证。前端 65/65 测试通过（含成员页 9 项），构建通过。页面组件测试使用模拟接口，真实接口回归使用上述服务；没有浏览器视觉验收，也没有压测。原始报告在同名 `target/user-journey-307e58d7d1e2/summary.json`。

- 最终运行 `87c9004a3ef2`：11/11 场景通过，49 次 HTTP 请求，清理错误 0。两名用户复用生产 Yjs 客户端，不是用两个假字符串对比。
- 冷恢复实际删除了指定集合中存在的 5 个 Redis key；2 次有限重连后，两个全新客户端正文与删除前完全一致。
- 此轮角色变更至旧连接关闭约 652 ms；首次普通重启那轮为 3497 ms。这是两次功能观测，不是稳定延迟指标或性能结论。
- 首轮 `26574d42a19a`：11/11，通过普通进程重启验收。加严 Redis 丢失场景后，`740eb35c3c65` 的第 7 场景失败，因为测试驱动未处理 `RECOVERY_IN_PROGRESS`；补齐与页面一致的 3 次重试上限（1.5/4/10 秒），最终复验通过。没有修改业务层来绕过恢复保护。
- 前端最终 56/56 测试通过，TypeScript/Vite 构建通过；Java Core/Collaboration 打包成功。
- 原始证据：`backend/services/yjs-codec/target/user-journey-87c9004a3ef2/summary.json`，同级保留前两轮报告及日志。上述运行针对未提交工作树，不声称远端 HEAD 已包含本次代码。

## 流程和通过条件

1. Alice、Bob 注册登录；Alice 轮换 Refresh Cookie、创建空间、文件夹与协作文档。未受邀的 Bob 不能读取空间。
2. Alice 发私聊和邀请；真实 Core Chat Outbox 投递卡片到 Rust；Bob 接受后能看到空间并发群聊。
3. 两人通过真实 JWT 申请一次性票据，连接 Netty；真实 Feign 调用 Core 验权。两人各编辑一次，最终文本一致，且 PostgreSQL 耐久确认使客户端待保存数清零。
4. Bob 选择字符区间，Alice 在前面插入文字；Alice 看到的 Bob 选区跟随相对位置移动。
5. Bob 断线后继续写草稿，Alice 在线编辑；Bob 重连后两边文本收敛，两人的修改都保留。
6. Bob 上传附件，Alice 下载字节完全一致；重命名、移动后仍能下载，私有存储对象确实存在。
7. 等待正文快照完成，停止 Collaboration，只针对**临时 Redis 中该测试文档的 7 个明确 key**执行删除（不存在的忽略），不使用 FLUSHDB/通配符。启动服务并创建没有本地正文的新客户端，从 PostgreSQL 恢复完全相同的内容；明确的“恢复中”按页面策略有限重连，不忽略其他错误。
8. Alice 把 Bob 降为 VIEWER：Core 事务 Outbox → 真 RocketMQ → 关闭旧连接；重连为 VIEW，只能看正文、下载附件，不能编辑或上传。周期权限检查调为一小时，15 秒内关闭的断言不依赖定时复核兜底。
9. Alice 移除 Bob：关闭连接，新票据/附件/群聊均被拒绝，原来的私聊仍可访问，Alice 的连接不受影响。
10. 删除打开中的文档：连接关闭，正文归档增量清空并保留删除墓碑。删除附件：清理任务完成，并以独立签名 HEAD 确认对象返回 404。
11. Bob 退出：旧 Bearer 和 Refresh Cookie 都被拒绝。

当前驱动还在第 7 项后插入上述 3 项恢复通知检查，总计 14 项。Chat 停止/重启只作用于本轮创建的进程；终态数据及租约故障只注入临时数据库。

## 怎么运行

入口：`backend/services/yjs-codec/scripts/user-journey.mjs`。脚本适用于当前 **Windows + WSL** 工作区，不是通用云端发压器。

准备：JDK 21/Maven、Node 22.12+、Rust；执行 codec 和前端各自的 `npm ci`。使用现有 WSL PostgreSQL（15432）和 RocketMQ（18081），WSL 默认 `FedoraLinux-43`、root。所需容器镜像为 `redis:8.10.1-alpine`、`rustfs/rustfs:1.0.3`。脚本会启动 Docker，不会重配既有数据库。

在仓库根目录构建 Java：

```powershell
$env:JAVA_HOME='D:\Corretto\jdk21.0.12_9'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
& D:\apache-maven-3.9.12\bin\mvn.cmd -pl backend/services/core-service,backend/services/collaboration-service -am package -DskipTests
cargo build --locked --manifest-path backend/services/chat-service/Cargo.toml
```

在 `backend/services/yjs-codec` 运行：

```powershell
node --import tsx scripts/user-journey.mjs
```

可选覆盖：`JOURNEY_JAVA`、`JOURNEY_WSL_DISTRO`、`JOURNEY_PG_CONTAINER`、`JOURNEY_MQ_CONTAINER`、`POSTGRES_PASSWORD`。脚本检查 5173、8080、8081、8082、8092、16382、18091、19001 端口；被占用就退出，不杀其他进程。

脚本自建三个随机命名的数据库（Core/Chat/Collab）、Redis 容器、RustFS 容器与卷，以及唯一 MQ Topic/消费组。Java 各限 320 MiB 堆、96 MiB Direct Memory，Redis 容器 128 MiB，RustFS 512 MiB。两个用户仅做少量操作；这些是测试进程限额，不包含已有 WSL/Docker 服务的内存。低内存机器请先释放资源。

无论成功失败都尝试清理本次创建的资源、私钥与应用进程，不删既有开发数据、不关闭用户原有服务。Docker 自启动策略可能拉起已有容器，脚本不会擅自更改该策略。原始结果放在 `backend/services/yjs-codec/target/user-journey-<随机ID>/`，包含 `summary.json` 和服务日志；Git 默认忽略。

报告记录启动时 Git HEAD/脏工作树、JAR/EXE/脚本/关键客户端源码 SHA-256、逐场景结果、清理错误。运行期间不要修改源码。失败的报告保留，不用后一次成功覆盖它。

## 验证边界

- HTTP 经过真实 Vite 代理；Core、Rust、Collaboration、TypeScript codec、PG、Redis、MQ、S3 均为真实服务，不生成假票据或模拟 Core 权限。
- 客户端直接复用前端 `YjsDocument`，在 Node 内连接真实 WebSocket。浏览器的 IndexedDB 由显式内存适配器代替，因此**不证明真实浏览器的存储配额、刷新恢复、DOM、中文输入法、下载对话框或视觉效果**。
- 前端组件/认证传输另有 `npm test` 和 `npm run build`；其中组件测试使用模拟接口，不能替代上述真实链路。
- 一个 Collaboration 实例，Nacos 关闭、Feign 显式本地目标；没有重测集群路由或高并发。三个测试数据库在同一个 PostgreSQL 进程里，生产物理隔离仍需部署决定。
- Redis 临时实例关闭 AOF；测试证明已归档正文能冷恢复，不证明 Redis 突然停电时未归档增量不会丢失。
- 权限传播耗时只是一轮功能观测，不能作为 P95/P99 或生产 SLA。

上述原始测试发生在提交前的本地工作树；之后的 Git 归档不等于针对新 SHA 重新执行测试。源码与可复用工具保存在开发分支，结果独立归档，固定链接见[测试索引](README.md)。
