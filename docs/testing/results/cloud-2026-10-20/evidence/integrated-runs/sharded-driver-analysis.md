# 分片驱动器：250/2 与 500/4 已完成短档对照

时间：2026-10-20 16:46 UTC。只读分析已完成轮次；未读正在运行的 32/200/600 输出、未启动服务或负载、未修改任何执行源码。以下两轮均使用 mock Core，不代表真实 Core 全链路容量。

## 结论先行

1. **500 档是驱动有效性失败，不能作为有效性能/容量点。** 全局 schedule p95=60.511 ms，worker 1/3 分别 66.100/61.761 ms，超过 50 ms 门槛。max ELU=0.844347 未越 0.85，不代表整体有效。500 次测量更新均最终收到 receipt，但固定测量窗内只有 499 次。
2. **125 receivers/worker 相同，不意味着 Yjs 工作完全相同。** 两档每个 worker 均处理 78,125 次二进制应用，但全局独立 writer 数从 250 变为 500，每份接收端 Y.Doc 的并发写入来源/结构不同。实测每次 receiver apply 的平均墙钟耗时由 0.110040 ms 变为 0.180339 ms；这是已测事实，具体 CPU 消耗分解仍未知。
3. **103.543 ms 是端到端 remoteApply p95，不是单次 Yjs apply p95。** 此轮并未保存单次 Yjs apply 分位数。现有证据支持优先检查驱动器的 Yjs 整合/分配/GC 和调度，不能直接归因 presence、整机 CPU 饱和或后端队列。
4. **Presence 不是 500 成员大 JSON。** 服务端快照上限 32 成员，每 worker 仍有 125 sockets；总广播与总解析工作随接收者增多，但不能据此解释每 worker CPU 增加。缺少实际 presence 帧数/字节数/解析计时。

## 原始证据定位

所有相对路径均以本文件所在目录为起点：

- A：`load-affinity-hot250-25-20-sharded2/`，scope `it-e72fcd8b-d3f2-46`。
- B：`load-affinity-hot500-25-20-sharded4/`，scope `it-ac5f1532-101a-40`。
- 两者 `raw-load/report.json`、`raw-load/config.json`、`raw-load/cleanup.json`；worker 原始报告位于 `raw-load/0-hot{250|500}-25-sharded/worker-*/worker-report.json`。
- 原始发送/receipt/接收完成时刻分别为各 worker 下 `sentAt.f64`、`receiptAt.f64`、`receiver-*.f64`，native little-endian Float64、同机单调时钟；下文 5 秒桶从这些文件重新计算，未平均各 worker p95。
- 后端样本：`raw-load/0-hot{250|500}-25-metrics.json`；资源：`monitor/resources.jsonl`、`monitor/result.json`；主机：`logs/host-stat-before.txt` 与 `host-stat-after.txt`。
- 两轮 `worker.mjs`、`shared.mjs`、`merge.mjs` 冻结副本各自逐字相同。worker SHA-256 为 `d324d7ce257b1f3dde5bb7acf69f59a381b6df294a9e86e3e32f97d4d9d62077`。完整源文件清单见各轮 `frozen-tools/sha256-manifest.json`，`lifecycle-result.json` 均确认 tool integrity。

## 结果与边界

| 指标 | A：250 clients / 2 workers | B：500 clients / 4 workers |
|---|---:|---:|
| 全局更新率、预热/测量 | 25/s，5/20 秒 | 相同 |
| driver validity | PASS | INVALID，排程延迟门槛 |
| offered / sent / final receipt | 500 / 500 / 500 | 500 / 500 / 500 |
| 固定窗内 accepted | 500 | 499 |
| 含预热更新 | 625 | 625 |
| 完整二进制 delivery 校验 | 156,250 | 312,500 |
| 全客户端最终文本校验 | 250 | 500 |
| 测量 remote 样本，排除 sender echo | 124,500 | 249,500 |
| 实际 placement | 250 全在 node 0 | 500 全在 node 0 |
| cross-node 样本 | 0 | 0 |
| worker CPU 合计，测量窗核数 | 1.113521 | 3.698244 |
| 最大 worker ELU | 0.559660 | 0.844347 |
| 全局 schedule p95 / p99，ms | 10.583 / 31.441 | 60.511 / 88.162 |
| remoteApply p95 / p99，ms | 42.106 / 84.720 | 103.543 / 145.935 |
| receiver Yjs apply 次数/平均，ms | 156,250 / 0.110040 | 312,500 / 0.180339 |
| drain，秒 | 0.7521 | 0.9669 |
| 树 RSS 峰值，MiB | 1,970.184 | 2,410.313 |

上述 B 延迟仅是**无效驱动轮次的诊断量**，不是通过的 SLO。两轮均未触 4 GiB RSS、3 GiB available 或 10 GiB disk 限制，`cleanup_verified=true`，全部 worker 正常退出、`workerCleanup.completed=true`。

A 的 `raw-load/durable-checks.json` 有 `verified=true, updates=625`，独立 PG 查询/重构通过。B 的此文件为 `[]`：生成器全体客户端文本与 PROGRESS watermark 验证完成，但 **B 不能声称独立 PG 查询/重构阶段通过**。这不是证明 PG 丢数据，而是该独立验证未完成。PROGRESS latency 本身也不是数据库 commit latency。

## 为什么每 worker 都 125 clients，CPU 仍不同

### 已观察的每 worker 工作量与成本

| 轮次/worker | receivers | receiver apply 次数 | 测量发送次数 | CPU 核数 | ELU | 排程 p95 ms | apply 平均 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| A/0 | 125 | 78,125 | 250 | .5662 | .5597 | 10.555 | .111708 |
| A/1 | 125 | 78,125 | 250 | .5473 | .5447 | 10.927 | .108373 |
| B/0 | 125 | 78,125 | 125 | .9046 | .8164 | 46.086 | .176838 |
| B/1 | 125 | 78,125 | 125 | .9436 | .8443 | 66.100 | .185990 |
| B/2 | 125 | 78,125 | 125 | .9336 | .8370 | 47.736 | .181201 |
| B/3 | 125 | 78,125 | 125 | .9164 | .8181 | 61.761 | .177327 |

B 的每 worker 本地发送更少，不能用发送次数增长解释。两档均每 receiver 最终有 625 updates、20,000 字符，但**并发来源数不同**：A 是 125 个 writer 各 3 次、125 个各 2 次；B 是 125 个各 2 次、375 个各 1 次。

冻结 `shared.mjs:43–60` 对每个全局 client 创建独立空 Y.Doc，固定 writer.clientID=index+1，再只向自己的文本末尾生成更新。它并非让 writer 先同步其他人的状态后编辑。于是新 writer 的首次插入是独立起点插入，接收文档的来源/冲突结构随全局 writer 数增长。当前依赖 Yjs 13.6.33 的 `node_modules/yjs/src/structs/Item.js:429–485` 明确有冲突链遍历、Set 插入与 client ID 顺序判定。

因此，**更多独立 writer 所导致的整合/分配成本，是有源码与时间趋势支持的优先假设**，不是已完成 CPU profile 的因果证明；不同发送先后、预应用与服务端到达次序也会影响实际结构。不能把额外 CPU 全部算到这段循环。

### 5 秒桶：变化发生在测量过程中

桶按全局计划 slot 归属，均有 125 个更新；remote 样本 A 每桶 31,125、B 每桶 62,375。新 writer 数按 global slot < clients 计算。

| 测量秒段 | A 新 writer / schedule p95 / remote p95 | B 新 writer / schedule p95 / remote p95 |
|---|---|---|
| 0–5 | 125 / 11.456 / 45.698 ms | 125 / 13.806 / 44.155 ms |
| 5–10 | 0 / 12.659 / 55.979 ms | 125 / 34.900 / 73.748 ms |
| 10–15 | 0 / 4.570 / 36.113 ms | 125 / 72.577 / 127.897 ms |
| 15–20 | 0 / 4.620 / 35.958 ms | 0 / 61.876 / 111.909 ms |

B 在前 5 秒并非一开始就全面迟缓。保存的每秒 `/proc` CPU ticks 在各 5 秒桶内取首末样本差（约 4 秒观测，不插值），B 的每 worker CPU 分别约 .534–.596、.952–1.014、1.093–1.140、.965–1.015 核；A 约 .499–.618 核。尾段首次 writer 不再增加，成本仍没有回到 A 水平，不能以单一“首次插入计数”完全解释。process CPU 可含辅助线程，超过 1 不意味着单 JS 线程超过单核。

### 必须分清计时口径

- 冻结 `worker.mjs:53–59` 的 `clientApply` 只包围 receiver `Y.applyUpdate`，但这是**墙钟**，可能包含线程被抢占/GC；覆盖预热、测量、drain 与 sender echo。它不包含此前 packet copy/CRC/校验、此后的 APPLIED、JSON.parse、本地 sender 预应用 (`104`)、snapshot (`66`) 或最终重构 (`125`)。没有单次分位数，也不能与仅测量窗 CPU 总量相减来分解成本。
- `merge.mjs:68–79` 的 remoteApply 是实际 sentAt 到其他 receiver apply 完成。sentAt 在 sender 本地 pre-apply/send 前 (`worker.mjs:104`)，因此包含发送端、服务端、网络、socket 排队、接收端处理及 Yjs；不包含 sentAt 之前的 arrival schedule lateness。

## Presence 与后端：可以说什么、不能说什么

- 所有 text frame 都先 `JSON.parse(data.toString())` (`worker.mjs:61`)，PRESENCE_SNAPSHOT/PONG 即便不另行处理仍有解析成本。每 3 秒每个 peer 发 PING/PRESENCE_UPDATE (`94–96`)。
- `DocumentPresenceServiceImpl.java:35,67,78–79,122–125,150–166`：快照最多 32 人，默认每 500 ms 同步并向所有本地连接广播，pending/busy 情况会跳过或合并；不是每帧 250/500 人。`RealtimeTextHandler.java:304–311` 与 `RealtimeMessageCodec.java:52–56` 显示每个接收连接独立 JSON 编码。源码推导总序列化/扇出会增长，但相同 125 sockets/worker 的名义接收频率与封顶 payload 不必增长。
- 两轮未记 presence/text 实际计数/字节/parse 时间，不能说 presence 是已测出的主要 CPU 来源。Binary broadcast 是一次编码后发给所有成员，包括 sender (`DocumentUpdateBroadcastServiceImpl.java:33–46`)。
- 后端 29 次采样（开始前、每秒、drain 后）显示 node 0 写队列最大 A=1、B=0，presence/sync queue 均 0，拒绝均 0；pending bytes 最大 49/98。采样不能排除亚秒尖峰。
- 开始前到最终 scrape 的 append mean A=5.492、B=5.752 ms，codec validate mean 2.602/3.040 ms；append max 127.626/51.453 ms，codec max 83.618/43.932 ms。queue wait 增量 625 次的 mean .262/.319 ms；最大观测 max 包含 setup，为 33.180/7.512 ms。没有持续写队列/codec 饱和证据。
- node 0 GC pause 增量 A 53 次/.230 s，B 80 次/.340 s；不是 Node worker GC 数据，也没有对应每次延迟尖峰的关联证据。

## CPU 争用与内存边界

`monitor/resources.jsonl` 初始根进程 start_ticks/100 与 elapsed_seconds 对齐共同单调时间，可重建近似测量窗。取窗内首末 20 个 1 Hz 样本（A 19.042 s、B 19.053 s）：node 0 约 .614/.885 核，node 1 .122/.104，codec .036/.033，Redis .022/.023；worker tick 差也吻合各自报告。B 总 receiver 扇出更多，节点 0 的 CPU 确实增加，但无足够证据断言它是阻塞来源。

保存 host-stat 为**整个 phase 窗口**，不是仅 20 秒测量：前 8 个 CPU 字段 delta 分母计算，A idle=77.081%、steal=2.897%、iowait=.145%；B idle=67.286%、steal=3.086%、iowait=.138%。这些是 host 汇总（9 个 cpu 行），**不能宣称整机 CPU 饱和或 steal 是本次恶化原因**；也不能排除特定核心、可用 CPU 配额/亲和性、GC/缓存/内存带宽等局部争用。缺少按测量窗的调度等待、CPU profile 与 worker GC 证据。

## 最小后续取证建议（本次未执行）

1. 保持原有全 receiver/Yjs/文本/耐久水位检查及 fail-closed gates。优先在单独受监控短轮加 Node CPU/GC 观测，区分 Yjs Item.integrate、JSON.parse、校验/序列化与 GC；profiling 轮不得直接拿来作正常性能点。不要放宽 50 ms 门槛。
2. 如需区分冲突复杂度与 socket 数，可另做明确标注的受控诊断：固定 500 receivers，但控制 active writer 数，再与全部 500 writers 比较。它改变负载语义，不能替代原场景或据此报容量提升；需另行批准后实施。
3. 若未来考虑 presence 优化，先加帧数/字节/encode/parse 与 event-loop wait 分项证据。现阶段不应通过关闭 presence、抽样客户端、跳过 apply 或加大队列来把无效结果“修成通过”。

没有从这两次短轮推导 uplift、容量天花板或真实 Core 容量。
