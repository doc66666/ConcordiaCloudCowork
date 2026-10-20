> 历史阶段报告：已被同目录 README.md 的集成、故障和容量结果取代。下文“未执行”仅描述当时阶段，不是最终状态。

# 云端测试阶段报告：编译及独立正确性回归

更新：2026-10-20 14:45 UTC（北京时间 22:45）。这是实际执行结果，不是完整并发验收。此前预检报告保留为 PREVIOUS-PREFLIGHT.md；其中「未安装工具、未编译」已被本报告替代。GitHub 认证阻塞已解决，原始硬资源保护通道仍不可用。

## 1. 结论和阶段状态

- 两个 Java 服务的主代码和测试代码编译通过，codec TypeScript 编译通过。
- 最终 **243 项不同测试通过，0 断言失败、0 错误、0 跳过**：codec 5、collaboration 独立 50、core 路由/票据 16、core 其他独立 169、本进程 loopback fixture 3。并非完整后端回归或全量集成通过。
- 首次 collaboration 50 项执行出现 42 项 Mockito 初始化错误；首次 core 16 项出现 3 项测试 stub 错误。失败证据未删除，修复后原选择全量重跑通过。
- 编译与正确性回归：部分完成，尚缺真实 Redis/PG/codec 集成一致性验证。
- 多节点故障验证、分级短测、长时间稳定性测试：全部未执行。没有跳过前置阶段后加压。
- 正式工作未触发保护阈值。监督器故障注入的 RSS、超时、监控失败保护性中止是预期自测，不能当作后端失败。
- 没有业务实现修改、断言屏蔽、放宽一致性判据、远端推送、外部服务或专用容器启动。

## 2. 环境、版本和授权范围

云端命令环境为 Debian 13.6 / Linux 6.18.55 / x86_64。内存总计约 9.7 GiB，无 Swap；正式阶段最低 MemAvailable 约 8.13 GiB。工作区约 32 GiB，正式阶段最少可用约 27.59 GiB。nproc=9 仅代表可见调度能力，不代表独占 9 核。

官方独立工具：Temurin JDK 21.0.12.1+1、Maven 3.9.16、Node 22.23.3、npm 10.9.9；下载地址及 SHA256/SHA512 校验值见 evidence/verified-downloads.json。只修改本次 PATH/JAVA_HOME，缓存和临时文件均置于专用目录。Docker/Podman/Redis/PostgreSQL 可执行文件未发现，没有安装或改动他人服务。

仓库完整 single-branch 克隆自 backend/development，无 depth/filter，is-shallow=false，原基线 37 个可达提交。源码基线及远端克隆时 HEAD 均为 **aa93985c918b68183487286a78fee82a4f71925a**，已验证包含该提交和 f8c6dda81b1c6338857bb5270820fbe08484d267。之后未拉取或改写历史。

本地分支 backend/testing-cloud-concurrency。实际阶段 SHA：
- codec/Java compile：78117efa0a544920582f4133b1822dde9ea546e7；只有监督器新增，业务/测试源码与基线一致。
- collaboration 50 项失败及启动 agent 后通过、core 初编译：a07cf38d72b6abc39b865e5a7b4b842dc4b1a6f6；启动 agent 为仓库外阶段脚本修正，随后提交记录。
- core 初轮 16 项：a73b2f98eb6e3140966df51e45bb92d6af211924。
- core 修复后 16 项：7f00f003970250812506b2e625c812712eb7e5ec。
- core 169 项：a8ba7b13050ad15a762b5d06ce54dfc2156ca296。
- loopback 3 项：**795febcfcf3f40c7eec258cd8067270ba64c956d**。这是最后实际运行源码 SHA；之后结果归档提交不是另一次实测。

用户明确同意仅编译和选定独立单测使用保守采样式替代保护，已披露它不等价于 cgroup 硬上限。原 run-cloud-check.sh、Compose 和全部一致性断言保持不变。原脚本 deps 初次因非 root/无 sudo 退出 2；systemd/cgroup 在命令沙箱不可见，提升执行初始化失败，不能据此断言宿主机没有 systemd。未调整沙箱或安全设置。

GitHub CLI 设备授权由用户亲自完成；实际 scopes 为 gist、read:org、repo、workflow。凭据按 CLI 提示明文保存在仓库外的专用目录，该风险已提前披露。认证配置不包含在报告、Git 或证据包中；授权不代表允许推送或其它任务修改。

## 3. 保护实现、运行场景及资源

新增 backend/services/yjs-codec/scripts/run-conservative-check.py，仅用于已批准的有限阶段。独立父监督进程每秒读取 /proc，记录子进程树 RSS、MemAvailable、工作盘余量；工作负载独立会话/进程组、nice=10、每阶段明确超时，串行运行。通过 pidfd 保持进程身份，终止仅限已观察到的本次子进程。低于 3 GiB 系统余量、超过 2 GiB 树 RSS、低于 10 GiB 磁盘、超时、监测不可用、清理不可验证即停止。工具安装、正常退出、低 RSS 阈值故障注入、超时及监控失效自测证据均保留。

Maven Xmx256m；单个复用测试 fork Xmx384m、DirectMemory128m、Metaspace192m、CodeCache64m、ActiveProcessorCount2；Node主进程384MiB上限。堆限制不等于总 RSS；采样峰值不保证捕获瞬时尖峰，也不能替代硬隔离。没有利用小堆宣称总进程树受硬限制。

| 阶段 | 结果 | 监督耗时 s | 采样树 RSS 峰值 MiB | 最低可用 GiB |
|---|---|---:|---:|---:|
| codec-deps | PASS | 10.009 | 125.5 | 8.54 |
| codec-typecheck | PASS | 2.007 | 192.0 | 8.49 |
| codec-unit | PASS | 3.008 | 263.7 | 8.32 |
| collaboration-compile | PASS | 59.086 | 361.7 | 8.29 |
| collaboration-loopback-unit | PASS | 6.017 | 504.5 | 8.14 |
| collaboration-unit | COMMAND_FAILED | 38.036 | 530.5 | 8.16 |
| collaboration-unit-startup-agent | PASS | 7.009 | 536.3 | 8.14 |
| core-compile | PASS | 25.025 | 347.7 | 8.29 |
| core-extra-unit | PASS | 12.015 | 506.7 | 8.17 |
| core-unit | COMMAND_FAILED | 7.011 | 493.8 | 8.13 |
| core-unit-fixed | PASS | 11.011 | 537.6 | 8.14 |

这些是编译/单测过程指标，不是服务运行性能。原始每秒资源数据、命令、stdout/stderr、退出状态和 cleanup_verified 位于 evidence/conservative-runs。全部正式阶段结束时 cleanup_verified=true。

测试选择详见 evidence/phase.sh。其余有真实 Redis/PG/MQ、节点子进程、压力驱动器的测试刻意未选择，不是将它们的条件 skip 算成通过。额外 core 21 类仅 mock/MockMvc 或小范围配置上下文；JWT生成一次 RSA2048、BCrypt成本4、少量有界线程，不启动完整服务。loopback 3项是 YjsCodecClientTest（1项、4次本进程临时HTTP请求）与 RealtimeServerTest（2项、127.0.0.1临时WebSocket，1 accept/2 I/O/4 auth线程，队列64）。不连接外部codec或真实存储。WebSocket用例断言正常关闭和绑定失败后事件循环全部终止；监督器另验证测试进程清理。

注意：Surefire 目录可能包含前一命令遗留 XML，不应直接累计该目录全部 tests 数；每次命令日志的最终 summary 和 explicit -Dtest 是本轮执行范围。报告 243 为最终成功选择的去重总数，不包含失败重试重复计数。

## 4. 失败定位与修复

1. collaboration 初轮：50项中8通过、42初始化错误、0断言失败、0跳过。日志为 Mockito inline Byte Buddy 无法通过外部进程 self-attach。采用 Mockito 推荐的 JVM 启动时 -javaagent 加载已从 Maven Central 获取的 mockito-core 5.20.0。没有改 MockMaker、关闭校验或降低系统安全设置。相同50项随后全通过。失败和成功日志/XML分目录保留。
2. core 初轮：16项中13通过、3个 RealtimeRouteServiceTest 报 UnfinishedStubbing。node() 在外层 when(...).thenReturn(...) 尚未结束时执行另一层 stub。修复仅将3处候选节点预先构造；所有原路由稳定性、排除回退、失效关闭及随机候选断言逐条保留。提交7f00f003970250812506b2e625c812712eb7e5ec，原选择16项重跑全通过。

没有发现可归因于业务实现的一致性断言失败，但独立mock测试通过不能证明跨节点或耐久数据一致性。

## 5. 容量、吞吐、延迟、一致性及瓶颈

有效且持续的并发容量、连接数/活跃编辑人数/总更新速率、吞吐、远端 apply p95/p99、持久化延迟、耐久队列增长、实际Redis/PG/codec资源及数据一致性：**均未测**。不报告0或用单测运行时间代替性能数据。没有运行500连接，更不声称500人高频协同。

已定位的只是执行环境的动态agent兼容性和测试fixture错误，不是后端性能瓶颈。没有有效同环境旧基线对照，不能报告任何优化提升百分比。

## 6. 后续最值得推进的三项工作及验证

目前没有依据宣称三个已证实的性能优化，优先完成能产生可信证据的步骤：

1. 固化单测可靠性。保留本轮 Mockito 启动agent方案及route stub修复，在原基线/修复分支使用相同选择、JDK及资源限制复现，确保失败来自已知测试工具而非把断言隐藏。进一步可在CI显式配置同等测试启动参数。
2. 建立隔离的真实存储正确性环境。最小完整文档集成需 Redis16380(AOF always,maxmemory256MiB)、PG15433(shared_buffers128MiB,max_connections30)、codec18090(heap192MiB)，以及测试JVM中的两个Netty实例。首选恢复受支持的宿主执行并验证systemd/cgroup/Docker；容器硬限额640/768/640MiB，测试进程树4GiB/High3500MiB/Swap0，检查实际限制和只属于本次的卷。若需改成用户态Redis/PG，不可沿用单测授权，应先批准新的安装、全生命周期预算/监督/清理方案；不能先启动后补保护。更小的第一步可仅部署专用 Redis 并运行 DocumentUpdateDedupRedisTest（随机scope、只清理自身key），无需PG/codec/多节点，但同样要先确认服务安装与全生命周期保护。成功标准是原集成组全部一致性断言通过，再做故障恢复。
3. 依据分层指标定位性能优化。正确性及故障验证通过后再16连接合计50更新/s短测，按原文分级、关键affinity/spread各交替3次，再120/600秒；同步采集驱动ELU/调度偏移、广播队列/GC、codec延迟、Redis/PG耐久指标。驱动ELU>0.85或调度p95>50ms应标注发压端受限。只有证据出现后才选择广播、codec批处理或归档优化，用相同环境对照验证，不预先编造收益。

原文门槛保留：启动MemTotal≥7.5GiB、MemAvailable≥5.5GiB、工作盘及Docker盘各≥10GiB；原加压停止阈值连续两次可用<1.5GiB、一次<1GiB、磁盘<5GiB、专用容器OOM/异常退出。apply p95≤100ms/p99≤250ms、durable p95≤2s、600秒无持续积压、停写60秒排空均不能放宽。500连接case仅全体25更新/s且≤30秒。

## 7. 清理、报告位置与交付

所有本次监督启动的Java/Node/工具进程均已结束，每次清理验证通过；短暂loopback fixture退出，没有常驻测试服务。没有创建Docker容器、卷、systemd单元，不存在需停止的本次外部依赖。仅移动自己产生的pycache到专用工具目录；没有清理他人数据、重启服务或全局杀进程。原失败现场及工具缓存保留。

仓库内报告：docs/testing/results/cloud-2026-10-20/README.md。完整阶段原始证据在其evidence子目录；原始测试target目录也保留。结果将以本地追加提交和完整Git bundle交付，不推送远端。认证目录、Maven代理配置及工具缓存不打包。
