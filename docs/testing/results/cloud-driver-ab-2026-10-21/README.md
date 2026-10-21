# 原驱动 / 两分片固定对照云端报告（2026-10-21）

## 结论

六轮按 smoke-a → smoke-b → a1 → b1 → b2 → a2 串行完成，全部有效 PASS，未重跑、未挑选成功轮。每轮九项统一验收、真实 PG 全文重构、源码完整性、资源及全树清理均通过。ABBA 两种实现都达到本轮固定 100 连接、全体合计 100 更新/秒、60 秒的验收要求；这不是长期持续容量或生产极限。

两分片两轮调度 P95 和每 worker ELU 均低于原驱动两轮，倾向说明分片减轻了单事件循环压力；同时它使用更多完整驱动 CPU/RSS，且包含有界接收批处理，不能宣称等资源收益、纯多进程收益或后端优化收益。原驱动本轮也通过，未复现上轮失败；对于旧失败根因及后端长尾是否主因，证据仍不足。不与旧机器/依赖/轮次算提升百分比。

## 版本、环境与保护

- 完整非浅克隆 backend/development，新目录独立。开发基线及必需提交：5da10f7633474c46309c364e781473cc3672b0bd，确认是实测提交祖先。
- 新分支：backend/testing-driver-ab-20261021-082105；六轮冻结同一实测 SHA：79c226c2210b3674c8d6c00898bc1dfe10eb3e6d。正式运行中不改源码/脚本、不 pull、不安装依赖。
- 适配来自固定历史 e45887541df39a4efac83423f852a57677cec5ad 的六份保护工具，仅调整本轮冻结清单。用户另行批准的最小修复将监督器自身 RSS 纳入统计，不改变归属、清理、阈值、心跳或信号算法；已单独提交并独立审查。
- Debian 13.6，Linux 6.18.55，9 个可见 CPU，内存 9.73 GiB、无 swap，初始 MemAvailable 8.80 GiB、磁盘 28.74 GiB。这些是当前执行环境视图，不据此断言云主机没有 systemd。
- 隔离官方工具：Temurin JDK 21.0.12.1+1、Maven 3.9.16、Node 22.23.3、Redis 8.10.1（libc）、PostgreSQL 18.6。下载校验及版本证据见 evidence/preparation；只在专用目录构建，无全局环境变更。构建/运行环境可能不同（本轮 Redis libc），不作跨轮因果推断。
- 双独立采样监督、pidfd 身份、subreaper、1 秒采样和相互 5 秒心跳。整树含依赖、Java、codec、driver/worker 和监督器自身，上限 4096 MiB；MemAvailable <3072 MiB、磁盘 <10 GiB立即停止，启动要求 ≥5632 MiB。外层 600 秒、内层 585 秒、phase 420 秒、Maven 360 秒，信号后先清理。
- 这是采样停止方案，不是 cgroup 硬隔离；1 秒内突增可能漏采，RSS 汇总可能重复计算共享页。全部六轮无保护触线，无清理失败。
- 专用回环 Redis 16380、PG 15433、codec 18090；每轮全新 PG 目录和 scope，不复用旧数据。Redis AOF always、PG fsync/synchronous_commit/full_page_writes 均开启。没有容器、没有操作其他业务数据或端口。

## 固定负载及通过定义

预热 5 秒、1 文档、32 字符、mixed=false、affinity、2 Java 节点、wakeup=true，poll=100ms、writeWorkers=4、writeQueue=64、archiveBatch=32。Java conservative heap256MiB/2 processors；原驱动与协调器 heap256MiB，两 worker 各256MiB。两分片有更多堆预算，接收事务最多8帧/64KiB。每客户端保留真实 Y.Doc、CRC、连续序号、全文校验，PG独立重构正文。全部连接实际集中 node0，不是跨节点分散连接容量。Core鉴权为受控测试替身，不是生产Core/Nacos/MQ/浏览器全栈验收。

不变门槛：每个 worker/原驱动 ELU≤0.85，调度P95≤50ms，应用P95≤100ms/P99≤250ms，耐久通知P95≤2000ms；执行、负载、场景、路由、正确性、driver、SLO、PG持久化及应用清理均 PASS，再验证外层资源、冻结及依赖清理。

## 每轮结果

延迟单位 ms。应用分位数来自接收端实际应用完成；分片使用全量精确样本，不平均 worker 的 P95。耐久通知为客户端收到持久化进度的延迟，不是纯 PG commit 延迟。

| 轮次 | 驱动 / 连接·合计率·秒 | 结果 | 应用 P95/P99 | 调度 P95 | 耐久通知 P95/P99 | ELU（原驱动/最大worker） | 整树峰值 GiB |
|---|---|---|---|---|---|---|---|
| smoke-a | original / 16·50·20 | PASS | 15.88/20.00 | 0.49 | 976.91/1020.96 | 0.072 | 1.716 |
| smoke-b | sharded / 16·50·20 | PASS | 16.43/20.62 | 1.11 | 987.35/1028.42 | 0.052 | 1.835 |
| a1 | original / 100·100·60 | PASS | 21.66/30.04 | 5.64 | 982.73/1024.64 | 0.583 | 1.882 |
| b1 | sharded / 100·100·60 | PASS | 19.90/27.27 | 2.38 | 981.67/1023.26 | 0.382 | 2.022 |
| b2 | sharded / 100·100·60 | PASS | 17.99/24.13 | 2.16 | 976.40/1018.52 | 0.357 | 1.991 |
| a2 | original / 100·100·60 | PASS | 22.10/36.96 | 5.29 | 978.59/1021.10 | 0.575 | 1.820 |

每轮 smoke 测量 1000 更新、1000 ACK、含预热1250、16客户端正文一致、PG重构1250；ABBA每轮测量6000更新/6000ACK、含预热6500、100客户端正文一致、PG重构6500，零丢更新/正文不一致。各 smoke 有15000应用样本、20000全量接收应用；ABBA有594000应用延迟样本、650000接收应用。每 B 轮两worker各3000测量调度样本/50客户端（smoke各500/8），退出码均0。

| 轮次 | 实测测量窗秒 | 窗内 ACK/秒 | 最终 ACK/配置秒 | 停写后 drain 秒 | 系统最低可用 GiB |
|---|---|---|---|---|---|
| smoke-a | 19.9992 | 50.002 | 50.00 | 0.554 | 7.499 |
| smoke-b | 20.0011 | 49.997 | 50.00 | 1.079 | 7.451 |
| a1 | 59.9991 | 100.001 | 100.00 | 0.990 | 7.290 |
| b1 | 60.0009 | 99.999 | 100.00 | 0.880 | 7.293 |
| b2 | 60.0011 | 99.998 | 100.00 | 0.127 | 7.322 |
| a2 | 60.0037 | 99.994 | 100.00 | 1.045 | 7.328 |

原报告 minuteWindows 和 persistence-diagnostics 保留各轮积压/水位读数；全文校验不以诊断水位或 PROGRESS 代替。本轮明确关闭 snapshot convergence，未做600秒，不能证明快照停写最终收敛或内存平台。

## CPU、分进程内存与 GC

下表完整 driver 包含协调器和两个 worker，不含 router；RSS 为同一采样时点并发总和的峰值，不相加各进程独立峰值。CPU 是各身份最后观测累计 CPU 秒的和，下界、含启动/收尾，不能冒充严格60秒测量窗CPU。逐进程 PID+start_ticks、首末/峰值RSS、CPU、角色来源全部在 evidence/resource-analysis.json。

| 轮次 | 完整 driver 峰值 MiB | 完整 driver CPU 秒下界 | Java节点合计峰值 MiB | codec峰值 MiB | PG峰值 MiB | Redis峰值 MiB | 主机 steal |
|---|---|---|---|---|---|---|---|
| smoke-a | 120.83 | 2.86 | 624.65 | 155.88 | 234.78 | 6.04 | 1.40% |
| smoke-b | 252.57 | 4.78 | 622.55 | 154.56 | 235.60 | 5.78 | 1.51% |
| a1 | 263.35 | 43.23 | 651.18 | 157.83 | 238.27 | 6.79 | 2.04% |
| b1 | 387.35 | 53.92 | 643.86 | 165.48 | 248.26 | 6.61 | 2.38% |
| b2 | 389.99 | 51.60 | 637.16 | 159.63 | 242.03 | 6.67 | 1.99% |
| a2 | 221.88 | 42.18 | 634.71 | 167.76 | 237.48 | 6.80 | 1.63% |

完整进程树还含 Maven/Surefire、router、监督器等，不能用上表业务组件相加替代外层总量。主机 steal 是全主机阶段前后计数差，不是本任务独占CPU指标。

| ABBA轮次 | 测量窗原驱动/worker合计 CPU 核 | worker各自ELU（原驱动单值） | node0 GC最终暴露次数/秒 | node1 GC最终暴露次数/秒 |
|---|---|---|---|---|
| a1 | 0.616 | 0.583 | 181/0.445 | 10/0.064 |
| b1 | 0.779 | 0.364/0.382 | 208/0.549 | 11/0.066 |
| b2 | 0.740 | 0.357/0.352 | 201/0.506 | 10/0.061 |
| a2 | 0.606 | 0.575 | 195/0.483 | 9/0.051 |

B 的测量窗 CPU 核只合计 worker，不含协调器，故另给上表完整driver下界。GC是采集结束时 JVM累积暴露值、含启动，不将缺失首样本label补零；可计算的严格delta与各label在JSON。未新增profiler，不伪造Node GC明细或GC因果关联。

## 关键阶段计时与归因

下表 node0 success 段平均毫秒来自首末timer计数/总耗时差，采集窗包含预热/测量/排空，不是精确纯测量窗。全部stage原始样本及node1/异常标签在各 raw/*-metrics.json；JSON汇总保留计数与最大采集max，均无failure/rejected计数。

| 阶段 | a1 | b1 | b2 | a2 |
|---|---|---|---|---|
| archive_commit | 0.5460 | 0.6118 | 0.7388 | 0.5462 |
| archive_due_delay | 13.9686 | 12.5572 | 14.2851 | 11.1514 |
| archive_read | 0.7052 | 0.7124 | 0.7033 | 0.6848 |
| archive_transaction | 2.9581 | 2.9922 | 3.4227 | 2.8779 |
| broadcast_queue | 0.2560 | 0.2724 | 0.2676 | 0.2385 |
| broadcast_write | 0.0065 | 0.0071 | 0.0069 | 0.0062 |
| codec_validate | 1.0776 | 1.1797 | 1.1004 | 1.0825 |
| progress_queue | 0.2076 | 0.2362 | 0.2384 | 0.1941 |
| redis_append | 1.4761 | 1.6467 | 1.4904 | 1.4166 |
| watermark_publish_transaction | 2.4110 | 2.4604 | 2.5298 | 3.3727 |

archive_commit 为事务管理器完成时间，不是纯 PG 服务端 commit；broadcast_write 为 Channel 写成功，不是客户端应用完成；watermark_publish_transaction 是归档提交后重新锁行并发布 Redis 水位的事务总耗时，不是首次 PG 归档提交耗时，也不是纯 Redis 发布耗时。均值不能排除长尾：a2的 broadcast_queue/codec_validate/watermark_publish_transaction 采集max分别125.50/160.26/178.82ms，同时a2应用max261.29ms、调度max156.42ms，但整体P95/P99仍达门槛。没有逐更新跨进程关联，不能据这些max断言同一次慢请求或唯一瓶颈。

综合倾向：两分片降低单worker事件循环/调度压力，代价是更多CPU/RSS；后端阶段平均值没有同幅改善，原驱动也全部过关。当前不足以证明后端持续长尾是旧失败主因，也不足证明旧驱动已不存在高档瓶颈。本轮不做容量上限结论。

## 失败、跳过、清理与证据

- 新版Node门禁25/25、Java JSON-only4/4 PASS；四项最终保护smoke PASS（正常、inner被杀、心跳停顿、outer被杀），27采样逐项核验监督器自身计入且清理归属不变。早期未修复口径的保护smoke另存，不当作修复后的证据。
- 真实依赖正常fixture PASS；故意杀本轮PG的fixture返回99是预期故障，确认捕获依赖退出及所有进程/端口清理，标为故障注入验证PASS，不冒充正常负载成功。
- 正式六轮 FAIL=0、SKIP=0、保护性中止=0。120/600、32/200、500、浏览器及旧矩阵为明确范围外，未运行。
- 准备阶段曾失败并原样留证：Redis校验文件解析字段错误；apt离线索引无包；Redis顶层make试图构建不需要的模块；PG构建缺m4。分别改用正确官方hash字段、官方Debian包元数据校验的用户目录工具、仅构建Redis core、官方m4包。没有改变业务、门槛或重跑正式测试。这些是准备问题，不记作负载FAIL。
- 每轮 outer/inner cleanup_verified=true；lifecycle owned_leaders_reaped/owned_ports_released=true且cleanup_errors为空，应用 cleanup与worker退出证据齐备。没有凭另一个exec里看不到PID断言清理。只停止本轮进程，无容器可清理。
- evidence/每轮含 acceptance/expected/round/command/真实退出码、raw report/config/PG全文/diagnostics/cleanup、Surefire、节点args/log、metrics、精确分片样本、资源与主机/Redis计数、冻结manifest。evidence/comparison.json为统一汇总；resource-analysis.json为衍生分析，原始文件保持不变。
- 留存本机原始证据（含未提交的专用已停机DB故障现场）在 /workspace/scratch/3c22ec760083/concordia-driver-ab-20261021T082105Z/runs；不会提交数据库、依赖缓存、GH认证、私钥或票据。认证仅用于用户批准的仓库操作，不包含于交付。850份证据已核验staged blob SHA-256，结果提交后的760个新增历史blob凭据模式扫描无发现；报告单独审核。
- evidence-manifest.sha256 校验全部交付证据；.gitattributes -text 保留原字节，提交后逐blob验证。新分支正常推送，核对远端SHA；不改旧分支、development，不force/rebase/squash。

## 下一步（最多三项，本轮未执行）

1. 若要定位上轮失败，在另一轮独立授权中固定依赖/机器与参数做有界重复，并同步主机steal/调度；先确认可复现，避免把环境抖动误当版本收益。
2. 针对已见codec/广播排队/水位发布尾部，设计同一更新的阶段关联时间线，保持实际应用与PG全文校验；用相关性证据区分服务器排队与驱动延迟，再决定是否优化业务。
3. 若继续改进发压工具，应在相同总CPU/内存预算下比较协调器+worker整体成本，并单独控制接收批处理变量；验收仍逐worker、全量客户端和PG，不以降低校验换容量。
