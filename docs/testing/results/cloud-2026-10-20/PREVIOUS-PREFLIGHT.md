# 云端并发测试报告：预检门禁阻塞

更新：2026-10-20 14:19 UTC（北京时间 22:19）。本报告替代本次 14:05 UTC 的初始预检报告；GitHub CLI 登录已解除源码克隆阻塞，但资源保护执行仍受阻。

## 摘要

完整克隆成功、版本与历史已核验、独立测试分支已创建。尝试交接脚本的第一条 `deps` 命令，脚本因当前非 root 且无可用 sudo 立即退出 2。没有安装 npm 依赖，没有开始编译、正确性回归、故障测试或压力测试。

这不是后端失败、OOM 中止或性能容量结论，而是环境保护前置门禁未满足。没有修改业务代码、削弱资源限额或屏蔽断言。未推送远端。

## 1. 源码、分支与历史

- 仓库：https://github.com/doc66666/ConcordiaCloudCowork.git
- 克隆分支：backend/development（不是 main）。使用 HTTPS 完整 single-branch 克隆，未使用 depth/filter；`is-shallow-repository=false`，基线可达提交数 37。
- 实际 checkout 基线：`aa93985c918b68183487286a78fee82a4f71925a`。
- 用户要求的 aa93985 与文档要求的 `f8c6dda81b1c6338857bb5270820fbe08484d267` 均经 `git merge-base --is-ancestor` 核验，退出码 0。
- 克隆后原工作区干净，已从该基线创建 `backend/testing-cloud-concurrency`。本次只新增报告与证据，不改写旧提交；期间没有 pull。
- 存在 `DocumentReadCoalescingTest.java`、`run-cloud-check.sh`、专用 Compose 配置。已重新阅读 checkout 中的交接文档；架构与保护配置已审阅。
- 上述 SHA 是实际预检源码基线；没有任何性能场景在该 SHA 上完成，因此不能称为已通过测试的版本。

首次匿名克隆失败后，用户亲自完成 GitHub CLI 设备授权。CLI 的全局 Git 配置写入因只读文件系统失败，改用单条 clone 命令的 credential helper 后克隆成功；没有修改全局 Git 设置，也没有把令牌写入 URL、日志或仓库。授权配置保存在仓库外的独立目录，不包含在本报告或证据包中。

## 2. 实际可见环境

| 项目 | 结果 |
| --- | --- |
| OS / 架构 | Debian GNU/Linux 13.6，Linux 6.18.55，x86_64 |
| 内存 | 总计约 9.7 GiB，初检可用约 8.7 GiB，无 Swap |
| 工作盘 | /workspace 约 32 GiB，总可用约 29 GiB |
| CPU | nproc 返回 9；lscpu 因 sysfs 不可见失败，不代表独占 9 核 |
| Java | JRE 21.0.12.1；javac 不在 PATH，未确认完整 JDK |
| Maven | 不在 PATH |
| Node / npm | v24.19.0 / 11.9.0，不是指定 Node 22 |
| Docker / Compose | docker 不在 PATH，未取得 daemon、容器清单或数据目录信息 |
| systemd / cgroup | 命令沙箱 PID 1 为 codex；systemctl=offline；/sys/fs/cgroup 不可见 |
| 权限 | uid 1000；sudo 不在 PATH |
| 监听端口 | 仅能检查沙箱可见范围，未见测试端口 15433/16380/18090；不是完整宿主机清单 |

不得将沙箱现象解释为「宿主机一定没有 systemd」。受支持的提升执行路径曾在 bwrap 初始化时因只读文件系统错误失败，命令未执行；因此宿主机资源控制、服务现状仍不能核验。改变沙箱安全限制不属于测试工具兼容性修复，未尝试绕过。

JDK/Maven/Node 的缺失可通过标准安装解决，但不能解决当前资源控制通道不可用的问题。仅为了把编译跑起来而绕过保护脚本，同样违反本次约束，故未直接运行 npm ci 或 Maven。

## 3. 实际执行及未执行项目

| 检查 / 阶段 | 状态 | 证据与边界 |
| --- | --- | --- |
| 完整 clone、分支、祖先、完整 SHA | 通过 | evidence/source.txt |
| run-cloud-check.sh 的 bash -n | 通过 | 仅语法检查 |
| check-cloud-result.mjs 与 summarize-load.mjs 的 node --check | 通过（受限） | 使用现有 Node 24，不是 Node 22 验收 |
| deps 保护脚本 | 门禁阻塞，退出 2 | 提示需要 root 以配置 systemd 限制；没有执行依赖安装 |
| Compose config / 实际容器内存限制 | 未执行 | Docker 不可用 |
| 编译与正确性回归 | 未执行（阶段跳过） | 无 Maven/Surefire 结果，不得说全部 skip 为通过 |
| 多节点故障验证 | 未执行（阶段跳过） | 未启动 Java 子节点和专用依赖 |
| 分级短测 | 未执行（阶段跳过） | 没有压力场景或连接 |
| 长时间稳定性测试 | 未执行（阶段跳过） | 没有 120s/600s 数据 |

这是预检阶段的保护性停止，不是运行中触发 HOST_MEMORY_HEADROOM、DISK_HEADROOM、CONTAINER_OOM 等监控阈值。没有生成 cloud-runs 或 cluster-load 性能报告。

## 4. 指标与瓶颈结论

有效持续负载、连接数、活跃编辑人数、总更新/s、吞吐、接收/远端 apply p95/p99、durable 延迟、队列/GC、资源曲线、丢更新及文本一致性：全部未测。未测不等于零，也不等于通过。

因此不能给出并发容量或后端瓶颈，不能把部署前置阻塞当作 codec、Redis、PG 或广播瓶颈。没有同环境旧基线对照，不能给出优化提升百分比。历史开发机的指标不属于本轮测试。

## 5. 后续运行的不可降低门槛

- Linux、systemd、cgroup v2 memory controller；至少 7.5 GiB MemTotal，每条命令开始前至少 5.5 GiB MemAvailable；工作盘和 Docker 数据盘分别至少 10 GiB 空闲。
- 整个测试进程树总限额 4 GiB，高水位 3500 MiB，禁用其 Swap。Redis 640 MiB、PG 768 MiB、codec 640 MiB，核对实际 Docker HostConfig.Memory/MemorySwap。
- 给系统、SSH、Docker 与助手预留约 2 GiB，并实时看 MemAvailable。连续两次低于 1.5 GiB、一次低于 1 GiB、磁盘低于 5 GiB、专用容器 OOM/异常退出均停止。
- 只使用专用数据卷和回环端口，不混跑新旧 collaboration 版本；不重启他人 daemon、不清理他人数据。
- 发压器堆上限 1 GiB；ELU >0.85、发包调度 p95 偏移 >50ms、GENERATOR_LATE、采样失败/OOM 视为发压端或资源受限，不作为后端极限。
- 500 连接低写入 case 是全体合计 25 更新/s，不能声称 500 人同时高频编辑，也不验证 500 光标的浏览器展示。
- 不放宽 apply p95 ≤100ms、p99 ≤250ms、durable p95 ≤2s、600s 无持续增长耐久积压、停写 60s 排空等既定判据。

## 6. 下一步三项优先工作

当前无有效性能样本，不应凭空指定三项已证实的后端优化。按优先级先建立可验证条件：

1. 恢复当前云电脑受支持的主机执行能力。验证 systemd、cgroup v2、可设置且实际生效的 MemoryHigh/Max/SwapMax，以及完整宿主机服务和端口清单。若需要改换执行环境，先由用户明确同意；不削弱现有限制。
2. 在保护条件满足后补齐完整 JDK 21、Maven 3.9.x、Node 22、Docker Engine/Compose v2。使用官方发行包及校验和，限定测试会话 PATH/JAVA_HOME；验证工具版本、Compose config 与实际容器资源限制，再从 deps 起逐阶段执行。
3. 用有效测试证据选择性能优化。按正确性→故障→短测→长测推进，关键 affinity/spread 场景交替各三次，保存原始报告、Redis 差值、GC/队列/codec/PG 指标；只有指标确认瓶颈后才决定广播、codec 或归档优化，再以相同资源基线验证收益。

## 7. 清理、归档和权限

没有创建测试 Java/Node 发压进程、systemd 单元、Docker 容器或数据卷，没有需要停止的测试服务。GitHub CLI 授权进程已退出，克隆已结束。没有全局杀进程、删除测试或非测试数据、修改 SSH、安全设置或 OOM 行为。

本目录包含中文报告及脱敏 evidence。GitHub 认证配置位于仓库外，不提交、不打包。登录状态实际显示的授权 scopes 为 gist、read:org、repo、workflow，以用户亲自批准的 GitHub 授权页为准。凭据在云端按 CLI 的提示为明文文件保存，此事实已在授权时向用户披露；权限不扩大为其他任务的发送、修改或推送授权。

本分支仅记录预检报告，无业务修复 diff。没有自动推送。需要的真正测试原始报告尚不存在。
