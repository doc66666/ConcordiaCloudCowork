# 2026-10-21 云端复验：诊断和阶段计时通过，100/100 短测门禁失败

## 结论

本轮重点复验新增工具与诊断，不挑战并发纪录。94 项去重后的定向回归通过，真实 PostgreSQL 故障诊断、真实 COMMIT 失败边界和新增 10 个计时阶段均取得实际证据。发压器提前退出、合成无效报告两个负向演练按预期保留原始失败并完成诊断/清理。

16 连接、合计 50 更新/秒、20 秒小档有效通过。100 连接、合计 100 更新/秒、60 秒虽全部客户端与 PG 正文一致，但驱动调度 p95 和应用延迟超线，整轮 FAIL，不计有效容量。遵守上一阶段失败即停止的要求，未运行 32/200、120/600 秒及 500 档，未反复重试挑选成功。无法证明新版本持续容量、长期 RSS 平台或快照完全收敛。

## 源码、环境与范围

- 原始开发 HEAD：`ae83da9fa8ce542c4cc3552eea811babd02b266f`，也是必含提交；`git merge-base --is-ancestor` 已确认。普通完整 clone，非浅克隆；期间未 pull、reset、rebase、squash、覆盖旧分支或推送。
- 新分支：`backend/testing-cloud-revalidation-20261021`。主要真实依赖/负载执行 checkout：`995ff1711b10eb5fca5408b3bd78da766d8c5db6`，仅增加测试及监督工具，无生产业务修改。较早编译/定向回归分别记录在各轮 source-sha 和冻结清单中；两个新增 PG 测试初次编译时尚未提交，文件哈希已冻结，随后单独提交。
- 新专用目录：`/workspace/scratch/3c22ec760083/concordia-cloud-revalidation-20261021T023440Z`。旧测试目录、旧分支、报告不改。
- Debian 13、Linux 6.18.55、9 个逻辑 CPU，约 9.7 GiB RAM、无 swap，开始约 8.8 GiB 可用，磁盘约 25 GiB 可用。具体版本见 `evidence/preflight-environment.txt`。
- 复用可核验的专用 Temurin JDK 21.0.12.1+1、Maven 3.9.16、Node 22.23.3、Redis 8.10.1、PostgreSQL 18.6。没有修改系统默认工具或其他服务。
- 同机回环、两个独立 collaboration JVM、真实 Redis/PG/codec；负载权限/Core 是受控替身，Core 路由/票据另外执行单测。没有浏览器、真实 Nacos/MQ 或生产全链路容量验收。
- 四份指定说明已阅读。保留原 `run-cloud-check.sh` 不变；不可从沙箱缺少 systemd/cgroup 操作能力推论宿主机没有 systemd。

## 保护与生命周期

本轮核对此前授权并恢复更保守条件：**所有本轮依赖、Java、codec、发压器、监测及子孙进程合计采样 RSS 上限 4 GiB；MemAvailable 低于 3 GiB、磁盘低于 10 GiB立即停止；启动至少 5.5 GiB可用**。未沿用此前特批 1.5 GiB 保留线。每秒独立采样、串行、低优先级、明确超时、日志/数据有界；每轮新 PG 数据目录、随机 scope，端口仅 127.0.0.1:15433/16380/18090 及本轮临时回环端口。

这是经授权的采样替代方案，不是 cgroup 硬隔离。存在采样间瞬间越线风险；RSS 相加还可能重复计入共享页。新增双监测互查心跳，pidfd 身份绑定、子收割与所属进程清理。正常、内层被杀、心跳停滞、外层被杀 4 个无服务自测均通过，无兜底清理介入。真实依赖正常和主动杀本轮 PG 的故障自测也验证了全树清理及端口释放。

19 轮正式执行均确认 outer/inner cleanup_verified；10 轮生命周期确认全部直属进程回收、专用端口释放。失败轮未额外查询 Redis 延迟保护清理。未建立 Docker 容器；未执行全局 kill/prune/FLUSHALL。未以另一次 exec 看不见 PID 代替清理证明。原始故障数据目录留在专用 runs，未加入 Git/交付包。

## 执行矩阵

| 项目 | 结果 | 原始证据目录（evidence/ 下） |
|---|---|---|
| 新保护工具 4 项自测 | PASS | guard-smoke-validation |
| npm ci、collaboration/Core 编译、codec TypeScript 编译 | PASS | 对应 codec-deps、collaboration-compile、core-compile、codec-typecheck |
| 诊断/阶段单测 11 + 原指标单测 6 | PASS 17，零跳过 | revalidation-unit、metrics-unit |
| Core 路由3、票据9、控制器4 | PASS 16，零跳过 | core-unit |
| codec 单测 | PASS 5 | codec-unit |
| Node 分片/批处理32、IPC生命周期3、门禁8 | PASS 43 | node-tools |
| 真实 PG 诊断 fixture | PASS 9 | diagnostic-pg |
| 真实 PG 事务边界 fixture | PASS 2 | transaction-pg |
| 双节点崩溃恢复、软亲和故障 | PASS 各1 | process-fault、affinity-fault |
| 实际发压器退出17 | 负向验收 PASS，原 Maven/生命周期保持失败 | diagnostic-early-exit |
| 合成无效负载报告 | 负向验收 PASS，原 Maven/生命周期保持失败 | diagnostic-invalid-report |
| 16/50/20 软亲和 | 有效 PASS | load-affinity-hot16-50-20 |
| 100/100/60 软亲和 | FAIL，驱动门禁及应用延迟不合格 | load-affinity-hot100-100-60 |
| 32/200 双节点、120/600秒、停写快照收敛 | SKIP：前置短测失败 | 无新运行 |
| 500/50及更高、完整矩阵、浏览器/Nacos/MQ | SKIP：本轮未授权/不在重点 | 无新运行 |
| 内存/磁盘保护性中止 | 实际负载无；自测故意注入监测/依赖故障不算容量失败 | resource-audit.json |

94 项为 17+16+5+43+9+2+2，不将同一个负载用例多次执行重复算作独立单测。

## 真实 PG 诊断及提交语义

新增 `LoadPersistenceDiagnosticsPostgresTest` 使用实际生产诊断 ConnectionSource 和原 SELECT；操作前验证本轮数据库 ownership comment，拒绝已有 schema，结束只清理其新建 schema。9 项覆盖正常水位/逐文档计数、缺失/损坏客户端报告 UNKNOWN、失败/无效报告不被 PG OBSERVED 升级、实际 ACCESS EXCLUSIVE 锁超时 SQLSTATE 55P03、专用慢 view 的 statement timeout 57014、关闭回环端口 08001/UNAVAILABLE、只读连接拒绝写入25006。设置核对为连接/网络1秒、SQL750ms、锁500ms；每次 capture 有限预算，无重试。每项前后行内容和 xmin 指纹相同，恢复锁/view 后另存恢复结果，不覆盖原失败。

新增 `DocumentArchiveTransactionPostgresTest` 使用生产 mapper、Hikari、Spring 事务管理器。临时 deferred unique 约束在真实 COMMIT 失败（23505），独立连接确认无更新行/水位、成功归档计数不增加、未发布。提交后发布边界抛错时，独立 PG 连接看到已提交更新/水位，计数保留，重试不重复计数。**发布故障为 mock 的 Redis/log 边界，不是实际 Redis 发布故障注入**；不能越界声称后者已验。

两轮完整启动后故意让真实 Node 子进程退出17/生成无效报告；Maven 分别保留 exit17断言和 OVERLOADED_OR_INVALID断言，finally 均生成 persistence-diagnostics.json（OBSERVED、STATE_MISSING），没有客户端证据时 UNKNOWN，未声称零丢失。它们没有真正发送更新，仅验证工具失败链路，非性能测试。非零实际数据与失败报告组合由上述真实 PG fixture 验证。

诊断原始路径：`diagnostic-pg/evidence/diagnostic-revalidation/<随机scope>/persistence-diagnostics.json`，及两负向轮 evidence/cluster-load/<scope>/ 下的同名文件。成功负载还保留独立 durable-checks.json，真实 PG 更新+快照重建全文验收并非 PROGRESS 推断。

## 负载结果（均为单文档、32字符更新）

| 指标 | 16连接/总50更新每秒/20秒 | 100连接/总100更新每秒/60秒 |
|---|---:|---:|
| 最终判定 | 有效 PASS | FAIL，不是有效容量 |
| 实测测量窗内接收吞吐 | 50.002/s | 99.987/s（仅观测值） |
| 测量窗发送/ACK | 1000/1000 | 6000/6000 |
| 含5秒预热PG更新 | 1250 | 6500 |
| 应用 p95/p99 | 26.37/100.33 ms | 153.58/346.47 ms |
| 耐久通知 p95/p99 | 997.74/1047.84 ms | 1026.81/1163.98 ms |
| 发压调度p95 | 1.01 ms | 56.68 ms，超过50 |
| 发压ELU | 0.0995 | 0.7132 |
| 整树采样RSS峰值 | 1.591 GiB | 1.928 GiB |
| 最低系统可用内存 | 7.584 GiB | 7.226 GiB |
| 全客户端/PG正文 | 16份/1250条一致 | 100份/6500条一致 |
| 最终独立PG archived/snapshot | 1250/1008 | 6500/6380 |
| 最终PG snapshot lag | 242 | 120 |

两轮都是真实软亲和，所有连接落 node0，node1仍运行；不是双节点均摊结果。100连接每人平均1次更新/秒，不应称100人持续高频输入。所有客户端逐帧校验、真实Y.Doc应用及最终文本核对不放宽。PG missingThroughArchived=0、rowsBeyondArchived=0、逐文档数量MATCH。此为有限样本的结构+正文验收，不是通用“永不丢数据”证明。

**耐久通知延迟是客户端收到 PROGRESS 的时间，不是直接测得单更新 PG commit 延迟。** 真实 PG 只读读数用于最终独立核验。最后快照仍滞后，未开启后续强制推进或快照补跑，不能称快照完全收敛。

## 分进程资源

以下为外层监督采样按归属身份分组的 RSS 峰值（MiB）；各组峰值不一定同一时刻，不能相加当作整树峰值。完整首末/样本/归属依据见 `evidence/resource-audit.json`。

| 进程组 | 16/50/20 | 100/100/60 |
|---|---:|---:|
| collaboration Java node0 | 328.22 | 362.98 |
| collaboration Java node1 | 314.43 | 318.96 |
| codec及helper | 154.84 | 154.79 |
| PostgreSQL全部子进程 | 230.97 | 247.42 |
| Redis | 5.80 | 6.89 |
| Node发压器 | 121.63 | 288.30 |

末段约9秒整树RSS分别增长35.23/78.04MiB，其中发压器增长30.92/78.55MiB；区间含排空和报告整理，**不能据此声称内存泄漏或内存平台**。Maven/Surefire、路由与监督器也纳入整体保护和原始分进程记录，不以只列应用堆代替总RSS。

## 新增阶段计时

全部10个阶段的 success counter 在小档第一至最后样本之间均正增长，详见 `evidence/load-affinity-hot16-50-20/stage-validation.json` 和 `evidence/load-analysis.json`；原始 `0-*-metrics.json` 保留所有采样。不能把预注册且count=0的指标当作覆盖。

100/100轮（包含预热/排空的观测区间）平均耗时：codec校验1.970ms、Redis追加3.457ms、归档到期滞后31.016ms、归档读取2.139ms、归档事务6.567ms、事务回调至管理器返回1.583ms、水位发布事务6.631ms、广播排队0.495ms、写完成0.009ms、PROGRESS排队0.415ms。粗直方桶上界见 load-analysis.json，不冒充精确p95/p99；也不能用平均数解释全部尾延迟。

archive_commit 含事务管理器提交及清理，不称纯 PG 服务端 commit；广播Channel写成功不等于客户端已应用。归档总事务包含子阶段，不相加重复计算。

## 失败定位与不能下的结论

100/100的原 report.status=PASSED 和 Maven成功只表示该层正确性/运行断言完成。现有 original driver 仅在严重迟到>1000ms等停止条件下设无效；最终严格门禁另外检查调度p95≤50ms、ELU≤0.85、零采样失败与路由/PG证据。本轮 check-cloud-result.mjs 正确抛出“Driver/metrics limited”，shell非零退出。load-validity.json因门禁抛错而为空，不能作为成功凭据，应引用 lifecycle/logs/phase.log。SLO脚本因前序失败未执行，但原始应用p95/p99明确超过100/250ms。**最终整轮判定以完整门禁为准**，未屏蔽断言或将表层PASSED包装成功。

这是既有分层报告语义的不一致，不能直接定性为本轮新增业务回归；尚无同环境旧提交严格对照。驱动使用约0.751个CPU核、ELU0.713，Yjs apply累计约23.98秒/650000次，调度尾部确实不合格。系统CPU采样均值约20.5%、峰值约49.5%，不能称整机CPU耗尽；内存未逼近停止线。后端平均阶段耗时较小亦不能排除其尾部贡献。没有本轮profile/隔离对照，不武断将全部问题归因客户端或新增埋点，不宣称后端容量上限/优化百分比。

归档lag观测最大107条、最终两节点均0，交付lag最大20最终0；快照lag节点样本最大365，最后独立PG仍滞后120。短测只能证明这一窗口的排空，不证明长期平稳。未运行600秒，分进程短时RSS趋势也不能推出内存平台。

## 最值得做的三项后续工作

1. 统一最终机器可读结论：保留原结果但新增单一总门禁结果（正确性、路由、驱动、SLO、PG、清理分项），失败也写出非空文件。以本轮100/100失败和负向fixture做离线回归，证明任何表层PASSED不能误当总PASS。
2. 在相同预算及保留全量验证前提下，下一轮做发压器独立CPU/定向profile或已有分片驱动对照，分离Yjs应用、调度与后端尾延迟。预先固定运行次数和判据，不挑最好结果，不以本轮失效数据推后端上限。
3. 驱动有效短测通过后，再补32/200及择一600秒，观察各进程RSS、PG归档/快照积压与停止写入后的只读收敛；另补真实Redis发布不可用而非mock的故障验证。成功条件仍需PG已提交事实、未丢已确认更新、清理及时，不能靠强制归档换通过。

## 留证、恢复与限制

完整原始运行目录保留在专用目录 runs；本报告 evidence/ 收入关键日志、冻结哈希、资源采样、原始报告、Surefire和只读分析，不包含数据库、缓存、npm/m2、GH认证配置或私钥。完整历史 Git bundle 与校验文件作为独立交付，可恢复本轮本地分支。最终提交/文件校验见 DELIVERY.txt。**未推送远端。**
