# 有界分片发压器（测试工具，不是业务服务）

## 来源和当前状态

从云端测试分支 `backend/testing-cloud-concurrency` 的 `8df63afc6f12659b089cb49085fd8c665e707a4b` 按文件纳入开发分支，保留原提交与报告历史，不执行 squash、rebase 或覆盖旧分支。移植后修正批处理用例中依赖云端临时目录的 import，并清除过时的“仓库外候选 / java-integration.patch”使用方式。

云端原始成绩按实际代码版本区分：阶段二 500 连接/总 35 更新每秒/60 秒通过；阶段三加入接收事务批处理后 500/50 仍没有有效容量通过。不能把当前批处理版自动标记为已达到阶段二成绩。原始证据在测试分支的 docs/testing/results/cloud-2026-10-20、cloud-2026-10-20-phase2、cloud-2026-10-21-phase3；本目录不复制大型日志或 profile。

## 运行边界

- 实际负载仅支持**同主机 Linux、小端**；所有服务监听回环。跨主机需要重做时间对齐和网络安全方案，不能直接复用 hrtime 差值。
- 原驱动仍为默认；Java fixture 显式使用 `-Dload.driver=sharded -Dload.shards=2 -Dload.worker-heap-mib=256` 才切换，脚本默认路径已在仓库中，无需临时目录或外部 patch。
- 支持 2/4/8/16 worker，堆选项 128/256/384 MiB；协调器 256 MiB。支持某参数不代表授权执行或内存够用，必须受外层整树资源保护。不得遇到失败后自动加线程/内存/机器。
- 计划最多 500 连接、900 秒、全体 2000 更新/秒；同时强制不超过 2000 万次接收观察、生成载荷估计不超过 128 MiB。实际许可取配置、外层监督器与用户预算中的最严格者。
- 每一时隙只有一个全局发送者，速率不会随 worker 数相乘；每端仍维护真实 Y.Doc，检查每帧载荷/CRC/身份/连续序号、独立 APPLIED 和最终全文。
- 每端最多 8 帧/64 KiB，下一事件循环立即应用，不人为等凑批。每帧仍单独 apply/ACK，但外层 Yjs transaction 合并 observer 事件；不是浏览器逐帧渲染等价测试。延迟计到事务清理后，包含排队，不可把摊销 clientApply.meanMs 与旧版直接算优化百分比。
- 原始时间样本落盘后有界排序合并，取全局精确分位数，不平均 worker P95。每个 worker 的 ELU/调度门槛都必须通过；一个 worker 无效，全案无效。
- 协调器、worker、排序和诊断均在外层监督范围内。进程退出/IPC 丢失按失败留证；报告必须含完整 worker 清理证据。
- 当前仍会保留客户端 CRDT 和有界原始序列；10 分钟 RSS 平台未证明，不声称已经解决长期内存增长。

## 无服务验证

在 yjs-codec 目录、已安装锁定依赖的前提下，以下用例不连接服务、不发压：

```sh
node --max-old-space-size=192 --test scripts/sharded/candidate.test.mjs scripts/sharded/receive-batcher.test.mjs
```

32 项离线用例覆盖精确合并、时隙/身份、最慢 worker 门禁、帧损坏、Yjs 批处理语义、顺序与错误中止。另有 `lifecycle.test.mjs` 的 3 项有限子进程/IPC 用例，不开监听端口，但需要对子进程设置保护；不能将它们等同于负载中杀 worker 的演练。

实际负载必须经审核过的云端监督流程和新建隔离 fixture 启动，禁止手工对已有服务配置直接运行脚本。现有 `run-cloud-check.sh` 硬保护入口保持原默认预算/小档位白名单；本次不扩大其压测规模。云端专用采样监督脚本留在原测试分支，不以它们自动替代 cgroup 硬限制。

## 验收证据

2026-10-22 状态：原驱动/两分片固定六轮云端对照已全部通过，完整报告、冻结版本和限制见[测试记录索引](../../../../../docs/testing/README.md)。[交接文档](../../../../../docs/testing/cloud-concurrency-handoff.md)保留已完成的执行流程，不授权自动重跑或扩档。`check-cloud-result.mjs` 要求真实 `--execution-exit-code`，统一输出 `acceptance.json`，同时检查驱动、SLO、PG与清理，失败也输出判定；不要再串用旧的“validity通过才做SLO”流程。

- `report.json`：原始负载状态、每端验证、实际落点、分位数和驱动有效性。
- `durable-checks.json`：成功场景中独立 PG 快照＋尾日志全文验证，PROGRESS 不能替代它。
- `persistence-diagnostics.json`：Java finally 对成功/失败轮次均做有预算只读 PG 水位/数量诊断；UNKNOWN/UNAVAILABLE 不等于通过，不能升级原负载状态。
- `cleanup.json` 和 workerLifecycle：应用与发压进程清理；外层监督器再核对整个进程树。
- `snapshot-convergence.json`：显式开启的成功负载后只读收敛观察；未开启就不宣称已测收敛耗时。

收到信号或触及资源停止线时，优先停止负载。诊断不能拖延外层强杀保护；硬终止后没有诊断文件必须如实写“证据缺失”。
