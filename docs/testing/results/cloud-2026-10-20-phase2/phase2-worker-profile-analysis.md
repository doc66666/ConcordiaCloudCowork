# Phase 2：500 clients / 25 updates/s / 8 workers 的 worker 0 短诊断

2026-10-20 17:17 UTC。只读处理已完成的 20 秒诊断轮；未运行测试、未修改源码，未读取正在运行的最终 35/s 轮。用户已缩小范围，本报告不建议增加长测或扩大测试矩阵。

## 结论与热点修正

**此次被采样 worker 的主要热点是 Yjs 状态向量生成，不是 presence，也不只是此前推测的冲突链扫描。** `getStateVector` 遍历 `store.clients`，为每个 writer 执行 `Map.set`；receiver 每次 `Y.applyUpdate` 在事务构造与 cleanup 阶段都会进入该路径。测量窗中此子树的采样墙钟权重约 6.33 秒，`Item.integrate` 子树约 1.36 秒，全部 `applyUpdate` 子树约 8.61 秒。

这加强了“同样 receivers/worker，但全局 writer 来源数增加，导致每份 Y.Doc 的单次事务工作量增长”的解释。**不能据此声称它精确解释了旧四 worker 失败的全部 CPU，或给出优化收益百分比**：本轮只有 worker 0 被 profile，配置已从 4 改为 8 workers，并且 profiling/trace 本身会扰动执行。

## 证据与诊断轮状态

BASE：`/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z`。

- 源版本：`2c85d37cf6407a1d7ea0dd1a33e4baa1dfd058ea`。
- 原始目录 S：`BASE/repo/backend/services/collaboration-service/target/cluster-load/it-0e3c2f07-e6dc-49`。
- Profile：`S/0-hot500-25-sharded/worker-0.cpuprofile`；GC：同目录 `worker-0.log`；原始 worker 汇总：`worker-0/worker-report.json`。
- 配置与时序：`S/config.json`、`S/report.json`、`S/0-hot500-25-sharded/{manifest,common-clock}.json`。
- 生命周期 R：`BASE/integrated-runs/phase2-load-affinity-hot500-25-20-sharded8-profile/`，包含冻结源及 `frozen-tools/sha256-manifest.json`。
- 外层监控 M：`BASE/integrated-runs/phase2-load-affinity-hot500-25-20-sharded8-profile-monitor/`，`resources.jsonl` / `result.json`。

本轮 driver/client/SLO 与 cleanup 均通过，500 次测量更新全在固定窗内 receipt，625 次含预热更新，312,500 次 delivery、500 个客户端文本校验。独立 `S/durable-checks.json` 明确 `verified=true, updates=625`。实际亲和放置在 node 0，仍为 mock-Core 负载，不是完整真实 Core 容量试验。

诊断 remote p95/p99=60.565/97.143 ms，global schedule p95=18.530 ms，max worker ELU=.811604。外层 RSS 峰值 2,953,281,536 bytes，未触 4 GiB，`cleanup_verified=true`。正常容量结果应使用后续**无 profile**轮，不把本诊断与未采样轮混为同口径重复测量。

## 测量窗裁切：依据与精度限制

- `common-clock.json` 的单调毫秒窗为 `[11853273.993888, 11873273.993888]`，长度 20 秒。worker 0 自报测量开始/结束为 `11853274.099607 / 11873274.334100 ms`，边界仅晚 .106/.340 ms。
- CPU profile `startTime=11833971001`、`endTime=11873577487`（微秒），共 31,574 samples；把 startTime 累加 timeDeltas 后落在同一量级的绝对单调时轴。
- 监控保存的 worker 0 PID=366、start_ticks=1183393、HZ=100，即启动时刻约 `11833930 ms`，比 profile 起点早 41.001 ms；profile 脚本 URL 指向 R 的冻结 worker，PID 与 report 一致。生命周期及初始化/最终阶段位置也吻合，支持两套时钟同源。
- 分析仅取与上述共同窗相交的 sample interval，并按交集长度加权。窗内共 15,101 个 sample interval、权重恰好 20 秒；`init`、`generateSamples`、`finalize` 子树窗内权重均为零，未把最终全局历史重构算入接收热点。
- **没有显式 V8-profiler ↔ hrtime 同步标记，因此是经独立时间量级/进程启动佐证的裁切，而非纳秒级校准证明。** 整窗前后各平移 50 ms 做敏感性检查，状态向量子树权重 6.306–6.333 秒、apply 8.580–8.609 秒，热点排序不变。
- sample interval 最大 76.274 ms。timeDelta 权重是栈采样的墙钟估计，会受漏采样、抢占、profiler 干扰影响，**不能当作精确 CPU 秒、函数调用总时间或精确占比**。下面同时保留样本数；不能把 inclusive 子树相加，因为存在包含关系。

## 裁切后热点

| 类别 | 样本数 | 20 秒窗内加权时间 | 占该窗权重 | 说明 |
|---|---:|---:|---:|---|
| idle | 7,787 | 9,468.788 ms | 47.34% | profiler 的 idle 分类，不等于 ELU 的反值 |
| applyUpdate 子树 | 5,946 | 8,608.841 ms | 43.04% | 主要来自 receiver message callback |
| getStateVector 子树 | 4,404 | 6,332.873 ms | 31.66% | 包含在 applyUpdate 中 |
| Item.integrate 子树 | 893 | 1,363.956 ms | 6.82% | 包含冲突整合路径，不是最大热点 |
| garbage collector 栈样本 | 209 | 270.374 ms | 1.35% | 采样权重，不等同 trace 的 pause 求和 |

主要 self 位置：`yjs.cjs:2850` 的状态向量 forEach callback 合计 6,185.120 ms；`Item.integrate` self 1,308.576 ms；worker message callback 自身 316.434 ms；writev 299.278 ms；cleanupTransactions self 249.920 ms；sampleForPacket 174.577 ms。这不是“JSON.parse 没成本”的证明，因为内建/内联工作可能归入回调或 runtime frame；只是本轮没有证据将 presence/JSON 解析列为主要热点。

源码（由该轮冻结 manifest 约束的现有 Yjs 13.6.33 依赖）：

- `repo/backend/services/yjs-codec/node_modules/yjs/dist/yjs.cjs:2848–2854`：getStateVector 对 `store.clients` 全遍历、创建新 Map。
- profile 路径一：receiver callback → applyUpdate → readUpdateV2 → transact → Transaction → getStateVector。
- profile 路径二：同一 callback → applyUpdate → transact → cleanupTransactions → getStateVector；`yjs.cjs:3282–3292` 显示 afterState 获取。
- `yjs.cjs:3355–3365` 还遍历 afterState；`9947` 起为 Item.integrate。
- 冻结 `worker.mjs:57` 的 `clientApply` 只包围单次同步 receiver apply。本轮 worker 0 全生命周期收到 39,375 次、累计墙钟 9,225.855 ms、平均 .234307 ms；它包括预热/drain，不能直接与上表仅测量窗数字相除或相减。

## GC：近似裁窗，不把日志量误当暂停严重

V8 trace 给相对启动毫秒，未提供显式绝对时钟锚点。用监控保存的进程 start_ticks 近似映射，测量相对窗为 `[19343.994,39343.994] ms`；启动 tick 量化与 V8 初始化存在偏移，故不能声称逐个 GC 与某条更新延迟精确对齐。早期 GC 的 profile 样本与日志相对时刻也显示约十几毫秒的启动基点差异。

整窗平移 ±50 ms 后统计相同：

- 223 次：221 次 Scavenge、2 次 Mark-Compact。
- trace 中主暂停字段（斜线前）求和 192.51 ms，单次最大 3.07 ms。
- GC 前占用最高 51.9 MB；GC 后约 17.0–37.1 MB。这里是 V8 trace 的堆占用，不是进程 RSS，也不是 old-space 专属数值。
- 全文件共 286 次 GC；上述仅近似测量窗，不混入前置 JOIN/初始化与最终重构。

支持的判断是：**该采样 worker 的本轮短测没有出现大 GC 暂停或明显逼近 256 MiB 堆上限主导的证据**。不代表其他 7 workers 或长时更高频负载没有 GC 压力；trace pause 不是 GC 总 CPU，后台/并发 GC 不能从这两个字段完整推算。

## 如何使用此结论

保持所有实际 receiver、Yjs apply、APPLIED、文本和 PG 校验不变，不改 payload/拓扑、不放宽有效性门槛。8 workers 把相同 500 receivers 拆为 63/62 个每进程，可减少每个事件循环串行处理的 fanout 工作，但没有消除每份 Y.Doc 的 500-writer 状态向量成本。

worker 0 ELU=.8116，而其余 7 个约 .5393–.5703，worker 0 CPU=.5604 核，其他约 .4959–.5315 核。只有 worker 0 开启 profile/trace，差异提示观测干扰/局部差异需要保留，不能定量当作 profiling 开销，更不能外推所有 workers。

本报告用于解释驱动成本，并把热点优先级从“可能主要是冲突链”修正为“此次采样中主要是每次事务的状态向量遍历/分配”。正常 500-client 结果以父级独立完成的无 profile 轮及其有效性、PG 和清理证据为准。按用户最新要求，在已安排的少量 500-client 轮后收尾，不由此再扩展测试或修改业务代码。
