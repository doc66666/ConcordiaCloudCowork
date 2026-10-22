# ConcordiaCloudCowork 云端并发测试交接

> 状态更新（2026-10-22）：下述六轮任务已完成并推送，全部有效通过。报告与 850 份证据见[固定对照报告](https://github.com/doc66666/ConcordiaCloudCowork/blob/94c482c73bc748b37790294736baff56a36440aa/docs/testing/results/cloud-driver-ab-2026-10-21/README.md)，其他批次见[测试记录索引](README.md)。
>
> 以下保留当时的任务、授权与命令作为执行记录，不是现在的新任务或再次运行的授权。当前回到功能开发；不要自动执行旧矩阵、再次安装依赖或追加压测。需要复测时另行明确场景、版本、资源预算与停止条件。本地不启动服务或压测。

## 已完成任务原文：原驱动 / 两分片对照（2026-10-21）

### 目标、源码和授权

上轮结果：`backend/testing-cloud-revalidation-20261021` / `e45887541df39a4efac83423f852a57677cec5ad`，报告 `docs/testing/results/cloud-revalidation-2026-10-21/README.md`。16/50/20 有效通过；100/100/60 数据一致但驱动调度 P95=56.68ms、apply P95/P99=153.58/346.47ms，最终失败，不能把原始 PASSED 当整体通过。

本轮只区分测试驱动开销与后端长尾。不修改 `src/main`、协议、Yjs 载荷构造、Redis AOF、PG fsync、鉴权或业务参数。允许必要的云端测试路径/安装/监督适配，但必须先审阅、提交、冻结，再开始首轮。**用户要求测试后提交推送新测试分支**；失败或环境阻塞也交付报告并推送。不得覆盖旧分支、force push、合并开发分支或反复重测挑最好结果。

从 `https://github.com/doc66666/ConcordiaCloudCowork.git` 完整克隆 `backend/development` 到新的专用目录（非浅克隆），记录完整 SHA。至少包含祖先 `ae83da9fa8ce542c4cc3552eea811babd02b266f`，并确认存在新版 `cloud-acceptance.mjs`、`cloud-driver-comparison.mjs`、`run-cloud-driver-round.sh`；仅核对祖先不够。创建唯一的 `backend/testing-driver-ab-YYYYMMDD-HHMMSS` 分支，整个负载期间不 pull、不安装依赖、不改源码。目录/分支已存在就换新名称，不 reset/覆盖。

### 统一验收

`check-cloud-result.mjs` 始终输出 JSON，失败返回非零；独立判定 execution、load、scenario、routing、correctness、driver、slo、persistence、cleanup，一个失败不阻断其他判定。

```bash
node backend/services/yjs-codec/scripts/check-cloud-result.mjs \
  /本轮报告父目录 /本轮开始标记 \
  --execution-exit-code 原始Maven退出码 --expected /本轮expected.json \
  > /本轮acceptance.json
```

必须传真实退出码。缺失/损坏为 UNKNOWN；PG 水位诊断不能替代全文校验。旧 `check-integrated-slo.mjs` 不再参与本轮，不再把空 validity 文件串到第二个脚本。`acceptance.json` 负责负载与应用清理，外层资源、源码完整性、依赖清理另行验证，**全部通过才算有效通过**。

测试夹具新增 `hasCompleteClientEvidence`：分片驱动仅因调度无效但已核对所有客户端正文时，仍继续原有 PG 全文验证，然后保留原始失败断言。不是补造更新、强制快照或放宽成功条件。

### 固定计划：两次 smoke，再 ABBA，最多六轮

机器可读计划：`node backend/services/yjs-codec/scripts/cloud-driver-comparison.mjs plan`。

| 顺序 / ID | 驱动 | 连接数 / 合计更新每秒 / 测量秒数 |
| --- | --- | --- |
| smoke-a | 原驱动 | 16 / 50 / 20 |
| smoke-b | 两分片 | 16 / 50 / 20 |
| a1 | 原驱动 | 100 / 100 / 60 |
| b1 | 两分片 | 100 / 100 / 60 |
| b2 | 两分片 | 100 / 100 / 60 |
| a2 | 原驱动 | 100 / 100 / 60 |

每轮全新 fixture/PG目录/scope，串行执行。预热5秒、1个文档、32字符、mixed=false、affinity、2个JVM、wakeup=true；poll=100ms、writeWorkers=4、writeQueue=64、archiveBatch=32。Java均 conservative JVM / 2 processors；原驱动及协调器堆256MiB，分片固定2×256MiB worker。分片总资源预算更高，必须报告真实CPU/RSS，不宣称等资源收益或后端优化收益。

保持每端真实 Y.Doc、CRC/连续序号/全文校验及独立 PG 重构。分片还包含最多8帧/64KiB的有界接收事务批处理，因此对照的是“两种驱动实现”，不是单独证明多进程的收益，更不是浏览器渲染等价实验。affinity把连接集中在一个节点，不算跨节点分散连接容量。

本轮不开 profiler、不追加 profile 负载，不运行120/600秒、32/200或500档。用现有阶段计时、每进程CPU/RSS/GC和驱动调度定位；证据不足如实报告，不临时扩矩阵。

两轮 smoke 全通过才进入 ABBA。ABBA中只有已确认的驱动ELU/调度或SLO失败，且客户端/PG全文/路由/清理/资源均通过，才允许保留FAIL后继续既定同档对照。分片因此造成Maven非零时，须用Surefire证明仅失败在最终无效状态断言。任何丢更新、正文不一致、未知异常、证据缺失、保护中止或清理失败，都停止余下轮次，记录SKIP原因；不得写忽略错误跑完整矩阵的循环。

### 保护与单轮入口

沿用上轮通过自检的双独立监督器＋前台依赖生命周期。依赖、Java、codec、发压器、worker、监督器的**整树采样RSS上限4096MiB**；MemAvailable <3072MiB或磁盘<10GiB即停止；启动至少5632MiB可用。保留1秒采样、相互心跳、pidfd身份校验、subreaper清理。它不是cgroup硬隔离，可以叠加已有硬限制但不能放宽停止线。单轮外层上限600秒，内部Maven360秒，信号后优先清理。

不用旧模板“4GiB测试组＋2GiB容器、仅留1GiB”的配置。不得关OOM killer、抢他人端口、开公网、全局kill/prune/FLUSHALL。服务仅回环，专用15433/16380/18090。资源不足就交付阻塞报告。

保护工具保留在历史测试分支：从固定 `e45887541df39a4efac83423f852a57677cec5ad` 提取以下文件到新的云端测试分支，只取这些测试文件且先确认目标不存在，不能覆盖整个当前checkout：

- `backend/services/yjs-codec/scripts/run-integrated-check.py`
- `backend/services/yjs-codec/scripts/run-integrated-lifecycle.py`
- `backend/services/yjs-codec/scripts/run-revalidation-protected.py`
- `backend/services/yjs-codec/scripts/freeze_integrated_tools.py`
- `backend/services/yjs-codec/scripts/guard-smoke/run.py`、`payload.py`

按旧流程准备 `$CONCORDIA_TEST_ROOT/repo` 和 `tools/`：JDK21、Maven3.9.x、Node22、Redis、PostgreSQL本地工具、专用Maven缓存/settings。运行任何Python监督/自检前设置 `export PYTHONDONTWRITEBYTECODE=1`，避免生成未跟踪pycache使源码干净检查失败。可以复用已校验的二进制，不复用运行中服务或旧PG数据；缺什么装什么，不改生产默认Java、不泄露认证。负载前完成npm ci、编译和依赖下载。

将当前 `run-cloud-driver-round.sh` 复制为 `tools/integrated-phase.sh`。这是**受保护生命周期内部的phase，不可裸跑**。云端必要适配明确如下：

1. `freeze_integrated_tools.py` 的 source_inventory 保留当前开发分支的 cluster-load、experiment-router、check-cloud-result 及全部 sharded/*.mjs，新增 `cloud-acceptance.mjs`、`cloud-driver-comparison.mjs`，phase指向上述当前脚本副本。不要用旧验收器覆盖新版。
2. 删除本轮不执行的旧check-integrated-slo和revalidation-fault-driver冻结入口；guard_inventory中旧环境tools/phase.sh、tools/run-protected.py换成当前实际执行源，保留Java/main、POM、锁文件、监督器和phase的冻结。新增工具的所有import也必须被冻结。
3. 只适配文件清单/路径，不改保护阈值。新增适配单独提交，工作区干净，六轮固定同一SHA；执行前后核对源文件与冻结副本哈希。不能在某轮失败后改工具接着测。

先执行新版 `cloud-result-gate.test.mjs`、JSON-only的 `DocumentLoadEvidenceTest`、监督器四项smoke，并验证专用依赖正常/失败退出的清理。无需重跑已通过的全部94项，不将旧结果算作新容量。

本次准备的本地验证仅为25项Node离线测试、4项Java JSON-only测试、两份历史原始云报告离线复核和脚本语法检查，均通过；没有启动WSL/Docker/数据库/服务或负载。历史16人报告仍PASS，100人报告同时标记driver与slo失败，PG检查保持PASS。Linux保护入口、真实双驱动对照和上述云端适配尚待Dot执行，不能称为已完成云端验收。

例如首轮经外层入口启动（路径已确认属于新专用目录）：

```bash
export PYTHONDONTWRITEBYTECODE=1
export INTEGRATED_PHASE_TIMEOUT_SECONDS=420
python3 "$CONCORDIA_TEST_ROOT/repo/backend/services/yjs-codec/scripts/run-revalidation-protected.py" \
  "$CONCORDIA_TEST_ROOT/runs/smoke-a" 600 -- \
  python3 "$CONCORDIA_TEST_ROOT/repo/backend/services/yjs-codec/scripts/run-integrated-lifecycle.py" \
  "$CONCORDIA_TEST_ROOT" "$CONCORDIA_TEST_ROOT/runs/smoke-a/lifecycle" smoke-a
```

等完成且核对证据后，将三处smoke-a换成下一既定ID。phase固定负载参数，Maven非零也生成 `lifecycle/comparison/acceptance.json`。硬杀导致文件缺失则UNKNOWN，不能伪造成功。

### 归档、汇总和推送

结果放新分支 `docs/testing/results/cloud-driver-ab-日期/`，每ID一个子目录。保留round.json、expected.json、command.txt、真实退出码、acceptance.json、原report/config、durable-checks、diagnostics、cleanup、Surefire、node参数/日志、metrics、资源采样、Redis/主机计数、源码/工具/环境哈希。记录实际JDK/Node/依赖版本及CPU/内存/steal，A/B必须一致。

根据真实outer/inner/lifecycle证据，为各ID生成 `protection.json`：

```json
{
  "cleanupVerified": true,
  "sourceIntegrityVerified": true,
  "resourceLimitsRespected": true,
  "evidence": ["supervision/outer-result.json", "supervision/inner-result.json", "supervision/lifecycle-result.json"]
}
```

这是字段示例，**不是预填结论**。未验证用false/null，附原因、峰值及停止线；原始证据复制到对应相对路径。负载失败可能使外层整体非零，应区分“负载失败但清理完成”和保护故障，保留原始非零状态。然后：

```bash
node backend/services/yjs-codec/scripts/cloud-driver-comparison.mjs summarize /实际归档根目录 \
  > /实际归档根目录/comparison.json
```

汇总不执行测试；任何arm失败则passed=false，即使对照实验本身完整完成。缺轮次UNKNOWN，中文报告解释SKIP，不同SHA不可比较。逐轮列出计数/PG、调度和每worker ELU、apply P95/P99、耐久通知、CPU/GC/RSS和阶段计时，结论为“倾向驱动受限/倾向后端长尾/证据不足”。不要挑最好轮或凭均值排除长尾。

原始日志受gitignore影响：脱敏后只针对本轮明确文件git add -f；本轮evidence路径设置 `-text` 保留原字节，核对提交blob与原文件哈希。不得提交PG目录、node_modules、Maven缓存、认证/私钥/票据或大dump。

保留适配提交和结果提交，不squash/rebase/amend旧历史。最后 `git push -u origin HEAD` 到新测试分支，并用 `git ls-remote --heads origin 分支名` 核对SHA。认证失败就报告，不索取明文token、不声称已推送。返回分支、完整SHA、报告链接、所有轮次结论和最多三项建议。**本轮要求推送，下方历史“不推送”说明不适用。**

---

以下为此前方案和历史记录，不是本轮追加任务。

## 当前结果与代码整理（2026-10-21）

云端业务源码为 `aa93985c918b68183487286a78fee82a4f71925a`。报告及各轮实际测试工具版本保留在 `backend/testing-cloud-concurrency` 的 `8df63afc6f12659b089cb49085fd8c665e707a4b`：

- [阶段一：正确性、故障与 600 秒负载](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63af/docs/testing/results/cloud-2026-10-20/README.md)：291 项去重正确性检查；100/100/600 affinity、32/200/600 spread 有效通过。
- [阶段二：500 连接扩档](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63af/docs/testing/results/cloud-2026-10-20-phase2/README.md)：500/35/60 通过，应用 p95/p99 62/94ms，PG 重构一致；不是 500 人持续高频写。
- [阶段三：500/50 失败与瓶颈](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63af/docs/testing/results/cloud-2026-10-21-phase3/README.md)：6 轮均无有效容量通过，模拟客户端 CPU/调度已受限；其中完整 60 秒轮次虽 3000/3000 ACK、500 份文本一致，仍因驱动无效和延迟超线失败，且旧脚本没有独立最终 PG 复核。

格式为连接数/全体更新每秒/秒。测试同机回环、非真实浏览器，负载鉴权为受控替身；真实 Core 单独做了功能验证，不等于全栈压测。长期 RSS 平台、真实 Nacos/MQ 全链路、新增多物理机验证尚未完成，不宣称后端容量上限或优化百分比。

开发分支只移植上述提交的可复用文件：三种进程测试的受限 JVM/可选 Mockito agent、真实 Core 用例、Core 路由 mock 修复、路由原子 ready 与拒绝静默 fallback、负载有效性门禁、分片驱动及离线用例。分片批处理属于测试工具，不改变生产 Yjs/Java 协议。原始日志/CPU profile/云端专用监督与安装脚本留在测试分支；未执行合并整个结果目录、改写历史或强制推送。

本轮新增 `persistence-diagnostics.json` 与 `ccw.document.stage` 分段计时，语义、预算和指标名集中在 [协作服务说明](../../backend/services/collaboration-service/README.md#验收收尾失败诊断与分阶段计时2026-10-21)；发压工具参数与保护边界见 [分片工具说明](../../backend/services/yjs-codec/scripts/sharded/README.md)。不要把旧版本成绩自动视为新增埋点后的成绩。

后续云端执行前须核对当前 checkout 的实际 SHA，以及新增 `LoadPersistenceDiagnostics.java`、`DocumentStageMetricsTest.java`；只检查历史祖先提交不足以证明已包含本轮收尾。任何测试开始前冻结本轮源文件/脚本和哈希，执行过程中不得修改或 pull。旧测试分支已有结果，新的验收使用新的 `backend/testing-*` 分支，不覆盖旧分支。

后续优先验证失败时 PG 不可用/超时/提前退出的留证、计时与提交语义、已有有效档内存趋势，再补多文档及真实 Nacos/MQ。若需要提高 500 连接写入率，应先隔离发压 CPU 并设计跨主机计时；不得放宽全量 Yjs/PG 校验。以下保留原硬保护执行模板，不自动沿用此前另行授权的采样保护或降低内存停止线。

本轮本地轻量检查（不启动服务/数据库/WSL/Docker，不发压）：Java 21 编译及 20 项定向测试通过（协作诊断/计时 17、Core 路由 3）；Node 24.12.0 下 32 项分片/接收批处理离线用例与 8 项报告门禁用例通过，移植脚本语法检查通过。Java 测试用 mock/EmbeddedChannel 检查提交失败不发布、发布失败保留已提交计数、诊断连接/查询失败和中断等；不是实际 PG 故障注入。真实 SQL 超时、Spring 全上下文、多进程负载与生产指标开销留待云端，未把本地轻量检查算作新容量结果。分片 IPC 生命周期 3 项本轮未运行，仍保留云端历史证据。

## 给 Dot 的任务

你接手 ConcordiaCloudCowork 的云端验收。允许你安装缺失的测试依赖、运行下述隔离测试、修复测试工具的 Linux 兼容问题，并保留修改记录；业务逻辑错误先定位、说明，不能为了压测通过而取消鉴权、丢弃更新、提前发送持久化确认、跳过一致性校验或扩大无限队列。未经用户另行允许，不推送分支，不操作其他业务服务或数据。

先读 `docs/03-architecture.md` 和本文，再读取对应测试源码。工作顺序是：环境和资源保护 → 编译与回归 → 故障验证 → 短测 → 长测 → 报告。每个阶段不过就停在该阶段诊断，不跳过失败去跑更大的负载。不要做浏览器页面联调。

## 从 GitHub 获取并核对源码

直接从 GitHub 仓库 [doc66666/ConcordiaCloudCowork](https://github.com/doc66666/ConcordiaCloudCowork) 拉取代码。正式开发分支是 `backend/development`，不是仍处于起步版本的 `main`；不需要传输或导入源码包。

在**尚不存在的新专用目录**克隆完整分支历史，不使用浅克隆。Git/证书若尚未安装，先按下文环境准备安装；若仓库需要认证，使用云端已有授权，不能把访问令牌写进 URL、日志或报告。

```bash
git clone --branch backend/development --single-branch \
  https://github.com/doc66666/ConcordiaCloudCowork.git /opt/ccw-cloud-test
cd /opt/ccw-cloud-test
git merge-base --is-ancestor f8c6dda81b1c6338857bb5270820fbe08484d267 HEAD \
  || { echo '当前版本不包含本轮并发优化与云端测试工具，停止测试'; exit 1; }
git rev-parse HEAD
git log -5 --oneline
git status --short
```

上面的 `f8c6dda` 是本轮代码与测试工具必须包含的提交，不要求 HEAD 恰好等于它，后续交接文档提交也应保留。确认存在 `DocumentReadCoalescingTest.java`、`run-cloud-check.sh`、`deploy/compose/cloud-benchmark/compose.yml`，然后阅读这份 checkout 中的本文。若已有专用 checkout，先核对 origin、所在分支和未提交改动；仅在干净的 `backend/development` 上使用 `git pull --ff-only origin backend/development`，再执行版本核验。出现分叉或本地改动就停止处理，不 reset、不强制覆盖。

记录实际 SHA、干净程度、机器规格、镜像 digest、JDK/Node/Maven 版本。核验完成后，从该版本执行 `git switch -c backend/testing-cloud-concurrency`，在测试分支记录修复和结果；整轮测试期间不再 pull 改变源码基线。保留原有提交历史，不 squash，不改写旧分支。若已有同名测试分支，先查看其来源，不覆盖。

当前实现包含：软亲和新连接选路，跨节点 Redis 日志兜底，PG 原始增量耐久与周期快照分离，以及本轮的原子水位读取、空闲轮次减负、有限唤醒合并。数据库新增 `snapshot_seq`，**禁止新旧 collaboration 版本混跑或对旧库直接做不兼容回滚**。只使用新建的专用测试数据卷。

## 环境准备

1. 先检查 `uname -a`、`cat /etc/os-release`、`lscpu`、`free -h`、`df -h`、已有容器/监听端口。这个预设要求 Linux、systemd、cgroup v2、至少约 7.5 GiB MemTotal、开始每条命令前至少 5.5 GiB MemAvailable。工作目录与 Docker 数据目录各需至少 10 GiB 可用磁盘，建议预留 20 GiB。不要清理其他人的数据来满足条件。
2. 需要完整 JDK 21、Maven 3.9.x、Node.js 22、npm、Docker Engine + Compose v2，以及 `git curl ca-certificates tar xz-utils util-linux`。仅缺什么装什么，记录版本；不要更换整机已有生产 Java 默认值，可以给当前测试会话指定 `JAVA_HOME` 和 `PATH`。
3. Ubuntu 24.04 可先检查发行版包，再安装 `openjdk-21-jdk-headless`；验证 `java -version`、`javac -version`、`mvn -version` 全部使用 JDK 21。发行版不同不要生搬 apt 命令，按其官方发行说明处理。[Ubuntu Java 安装说明](https://ubuntu.com/developers/docs/howto/java-setup/)
4. Maven 若缺失，使用 Apache 官方 3.9.x 二进制包并校验发布校验和；Node 使用官方 22.x Linux 对应架构包并校验 SHASUMS，不从随机镜像下载，不把 `curl | bash` 当默认安装方式。[Maven 下载](https://maven.apache.org/download.cgi)、[Node 官方下载](https://nodejs.org/en/download)
5. Docker 若缺失，按实际系统使用 Docker 官方安装流程；已有 Docker 不卸载重装，不重启影响他人的 daemon。[Ubuntu Docker 安装](https://docs.docker.com/engine/install/ubuntu/)
6. 使用专用 checkout；确认 15433、16380、18090 未被其他业务占用，已有 `ccw-cloud-bench` 项目必须核对归属。受控票据测试能绕过真实用户鉴权，所以所有测试端口只允许回环，不开公网安全组，不启真实生产网关。

先执行 `bash -n backend/services/yjs-codec/scripts/run-cloud-check.sh`、两个 `.mjs` 的 `node --check`，以及 `docker compose -f deploy/compose/cloud-benchmark/compose.yml config --quiet`。若 Docker 不支持本文件的资源限制，停止处理兼容性，不能删掉限制继续跑。

## 内存预算和保护

| 资源 | 硬上限 | 说明 |
| --- | --- | --- |
| 两个 Java 子节点、Maven/Surefire、Node 发压器和路由器的整个测试 cgroup | 4 GiB 合计 | 不是每进程 4 GiB；高水位 3500 MiB，禁止测试组使用 swap |
| document Redis | 640 MiB | Redis maxmemory 256 MiB，noeviction，AOF always；其余为进程/AOF 余量 |
| document PostgreSQL | 768 MiB | shared_buffers 128 MiB，连接上限 30 |
| TS codec | 640 MiB | 主线程堆 192 MiB；有界 worker，容器计入整体开销 |
| 主机、SSH、Docker daemon、Dot 等 | 约 2 GiB 余量 | 不是硬隔离保证；还要看真实 MemAvailable |

容器合计上限 2 GiB，测试组 4 GiB。不要同时运行完整 Core/Nacos/RocketMQ 栈、额外 IDE、第二组测试或其他大任务。Java 节点各 Xmx384m、direct128m、metaspace192m，并限制处理器数量；**堆大小不等于 RSS**。内存不足可降低负载，不可先撤掉限制。Docker 默认并不限制容器内存，因此要核对实际 HostConfig.Memory/MemorySwap，而不只看 YAML。[Docker 资源限制](https://docs.docker.com/engine/containers/resource_constraints/)、[systemd 内存限制](https://www.freedesktop.org/software/systemd/man/latest/systemd.resource-control.html)

`run-cloud-check.sh` 会创建专用 systemd 单元，将整个进程树纳入 4 GiB 上限，并设置总时长上限；外部监视循环保存主机内存、容器状态、cgroup 指标。MemAvailable 连续两次低于 1.5 GiB，或一次低于 1 GiB，或磁盘低于 5 GiB，或专用容器 OOM/异常退出，就停止本轮和专用依赖，保留数据卷与报告。采样并非实时硬保证，cgroup 是另一道保护；任何方案都不能保证主机绝不会崩溃。

不要运行 `pkill java`、`pkill node`、`docker system prune`、`docker volume prune`、`FLUSHALL`。停止只能针对本次创建的单元、PID、Compose 项目。不得关闭 OOM killer、修改 SSH 服务或无条件创建巨大 swap。

## 启动与正确性验收

以下命令在仓库根目录逐条执行，确认上一条结果后再继续；若已经 root，可省略 sudo。`-E` 保留当前会话的 PATH/JAVA_HOME；脚本会再次核对版本。

```bash
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh deps
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh codec-typecheck
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh codec
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh compile
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh unit
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh core-unit
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh infra
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh integration
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh failover
```

`deps` 在 Linux 安装 codec/driver 的依赖。专用 Compose 的 codec 挂载**这份 checkout 的源文件和 node_modules**，使用 Node 22 执行当前 `src/server.ts`，不是旧的 local-patch 镜像；不要复制 Windows 的 node_modules。三个容器以回环端口供测试访问，JVM 由 JUnit 启动，不需要手动开两个应用。

每条命令的环境、日志、退出状态在 `backend/services/collaboration-service/target/cloud-runs/`。Surefire 报告会被后续执行更新，**每阶段结束立即另存报告到对应 run 目录**。核对 tests run / failure / error / skipped，不可把全部 skip 当通过：

- `DocumentReadCoalescingTest`：MGET 状态一致性、缺失/删除状态不放行、空闲文档不读日志、新 JOIN 与 durable 水位变化仍能通知、提示集合有上限。
- `DocumentSnapshotIntegrationTest` 等：原始增量耐久不被快照失败阻塞，CAS 不覆盖删除/恢复/其他快照；历史增量缺失不能推进假快照；从 PG 快照加尾部恢复出真实文本。
- `DocumentProcessClusterTest`、`DocumentAffinityFailureTest`：双 JVM、仅杀自己创建的节点、重连去重、故障后同文档跨节点共存、漏通知仍由轮询补齐、接收端与 PG 内容一致。
- 缺少真实 MQ/Core 外部环境而跳过的测试单独列出。`core-unit` 只测选路/ticket 逻辑，不能宣称已验证真实 Nacos 的端到端发现、真实权限撤销 MQ 或公网故障。

若新代码不能编译或用例失败，先保留日志，定位原因并记录修复补丁；不直接屏蔽断言。上线迁移兼容性和真实 Nacos 联调是后续单独验收，不把 8 GiB 机器上的隔离压测冒充整个系统验收。

## 分级加压

一次命令只测一个场景，之后所有子进程退出。起步：

```bash
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh load affinity hot16-50 20 true
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh load spread hot16-50 20 true
```

通过后按下表逐层推进。affinity/spread 是测试工具制造的连接落点，不是生产 Nacos 本身；实际落点要用 report.placement 和节点连接/房间指标核对。

| 阶段 | case | 时长 | 目的 |
| --- | --- | --- | --- |
| 热点阶梯 | hot32-75 → hot32-100 → hot32-125 → hot32-200 | 每组 60s | 少量连接提高总写入率，定位 codec/Redis/归档/广播瓶颈 |
| 较多在线者 | hot100-100 → hot100-200 | 每组 60s | 总更新率不变时观察扇出成本 |
| 多文档 | spread32-100 → spread32-200 | 每组 60s | 8 个文档，观察公平性与总体吞吐 |
| 多连接低写入 | hot250-25 → hot500-25 | 每组 20s，最多 30s | 250/500 连接，**全体合计 25 更新/s**，不是每人 25 次/s |
| 长时间稳定性 | 已通过的 hot100-100 / hot32-200 | 先 120s，再 600s | 持续归档、快照、内存和队列不能随时间一直增长 |
| 轮询兜底对照 | 一个已通过的中低负载 case | 60s | 第五参数 false，关闭提示后仍完整一致 |

例如关闭提示：

```bash
sudo -E bash backend/services/yjs-codec/scripts/run-cloud-check.sh load spread hot32-100 60 false
```

同等资源下，对关键场景 affinity/spread 至少各重复 3 次，交替顺序；记录每次结果与中位数、范围，不能只挑最好的一次。500 连接不是第一轮起点；出现资源、驱动器或一致性失败，停止向更高一档推进。不会要求在这台机器上同时跑 500 人的完整浏览器。

发压器会真的对每个接收者执行 `Y.applyUpdate` 和正文核对，既占 CPU 也占内存。若 eventLoopUtilization >0.85、计划发包 p95 偏移 >50ms、GENERATOR_LATE、采样失败或发压器 OOM，应标记“发压端/资源受限”，不能当后端吞吐极限。Node 堆上限 1 GiB；不要为得到结果直接放大到 4 GiB 抢占整机。下一步可以拆出第二台发压机，但需先说明需要的工具改造和网络安全措施。

`load` 脚本会核对新生成的报告、PG durable-checks 和 cleanup。原 JUnit 可以成功记录“过载”而 Maven 仍返回 0，所以脚本另有报告门禁；收到非零退出必须读取原因。脚本通过只是正确性/发压有效性的门禁，**不是已满足体验 SLO**。

## 指标和判定

同时记录连接数、活跃写入者、文档数、总更新/s、payload/文档体积、持续时长。浏览器在线、活跃编辑和单文档广播是不同的容量维度。Presence 当前名单上限 32，500 连接测试不能证明 500 个光标同时渲染。

每轮收集：

- 发出/接收/未确认/未发出的数量，异常断连、重试、限流/拒绝、client text 与 PG text 的一致性。
- UPDATE_RECEIVED p50/p95/p99、远端 Yjs apply p50/p95/p99、durable PROGRESS 延迟、发包调度偏差。
- 每分钟的延迟与归档进度，head－durable、durable－snapshot、节点 delivery lag；多节点重复观测的水位不可直接求和当全局积压。
- Java RSS/heap/GC、worker 队列与拒绝、pending bytes、codec validate/merge 时间、PG 保存/快照时间、CPU 与磁盘 I/O。保存 Redis INFO commandstats/stats/memory/persistence 的前后差值，检查 MGET/GET/XREAD/PUBLISH 调用量与失败写入，不关闭 AOF always 来美化结果。
- Docker OOM 状态、容器实际内存上限、systemd MemoryPeak/Result；记录 CPU 被限额或 steal time，区分 CPU 争用与应用瓶颈。

原始报告在 `target/cluster-load/it-*/`。对**当前轮唯一目录**运行：

```bash
node backend/services/yjs-codec/scripts/summarize-load.mjs /实际本轮目录
```

作为本项目的初始评估目标，而非行业标准：有效发压下无丢更新/文本不一致/意外断连，远端 apply p95 ≤100ms、p99 ≤250ms，耐久通知 p95 ≤2s；600s 内不存在持续增长的耐久积压，停写后 60s 内排空。快照可暂时落后，但需观察能否周期推进和停止写入后的收敛。未满足时如实报告是哪一项，不自行放宽后宣布通过。

本轮收益要与相同云机、相同依赖、相同资源上限的优化前代码对照。`18df315` 是本轮同步减负前的基线，但其快照解耦同样尚未验收。旧基线测试工具有 Windows 限制：可在**另一个 worktree**仅移植 Linux/资源限制相关测试工具，不能混入新业务代码；记录完整测试工具补丁。两版本串行执行，不能共用正在写的测试数据，不能强行重写历史。若来不及做有效对照，只报告当前容量，不声称提升百分比，更不能直接和旧开发机的数据算增益。

## 收尾与交付

1. 停止本次创建的 systemd 单元及子进程；确认没有残留 Java/Node 发压进程。运行 `docker compose -f deploy/compose/cloud-benchmark/compose.yml stop`，只停专用测试容器。默认保留数据卷，不自动 `down -v`，便于故障复盘。
2. 原始结果保留在 target；把脱敏后的报告、关键日志、环境清单、修复 diff 和结论归档到新测试分支的 `docs/testing/results/cloud-日期/`。不提交 ticket、密钥、数据库密码环境文件、大型 dump 或 heap dump。没有用户另行授权不推送。
3. 给我中文总结：实际跑了哪些、哪些 skip/失败、是否发生保护性中止、最大**有效且持续**负载、瓶颈证据、这轮优化是否有可归因收益、下一步最多 3 项建议。区分“单机上双 JVM”与真正多物理机集群，区分一致性验收与浏览器流畅体验。
4. 若环境条件不满足，报告缺失条件和已完成项，不绕过保护强跑。测试报告需说明同机压测的 CPU/内存竞争，不能声称本次已验证 Redis/PG 高可用、网络分区或任意机器崩溃时零数据丢失。
