# 2026-11-30 恢复 Nacos 的云端功能验收

当前已恢复 Nacos 单实例，保留 Core/Collaboration 注册发现、Feign 服务名调用和文档软亲和选路。应用产物仍来自 `8eadfc0`；只调整部署配置，无业务代码变更。原未提交 Agent 扩展未改动。

## 证据

- `journey-results.json` / `journey-*.png`：7 项真实浏览器功能通过，两个独立用户上下文，公开 HTTPS/WSS。包括邀请、协作、文件保存、群聊、撤权和退出拒绝旧 JWT；不重复调用付费模型。
- `restart-results.json` / `restart-restart-persistence.png`：整个 Compose 栈停止再启动后，正文和文件与先前键入的预期内容逐字一致。
- `registry-verification.txt`、`registry-after-restart.txt`：健康注册、loopback HTTP 端口和公共 WSS 元数据；运行配置断言 Feign 固定 URL 已移除、soft-affinity 已开启。
- `memory-samples.json`：首轮 12 次约 78 秒观察，Nacos 566.6～567.6 MiB；最低 MemAvailable 1167.6 MiB。
- `memory-after-restart.json`：最终 768 MiB 配置重启后 6 次采样，最低 MemAvailable 1117.6 MiB。
- `final-state.json`、`final-state.txt`：最终所有容器运行，修复后的整套重启无自动重启/OOM；Nacos 实际 234 个线程/进程，PID 配额 512，pids.events max=0。
- `backup-restart.txt`：含 Nacos 数据的新备份及哈希校验；没有实际覆盖卷恢复。初次部署中的三个数据库 dump 隔离恢复见上一轮证据。
- `jvm-and-swap.txt`：实际 JVM 堆参数和短时换页观察。

## 发现并修复

1. Nacos 3.1.1 管理员初始化旧 v1 API 返回 410，改用 v3 API，未降低控制台鉴权。
2. 初始 PID 配额 192 达到上限；gRPC 因无法创建 native thread 断开，Core/Collaboration 注册失败并重试。这里不是整机 OOM；当时 memory.events oom/oom_kill 为 0。调整 PID 配额到 512 后恢复。失败期间日志未当作成功记录，最终注册及浏览器流程均重新验证。
3. 初始 640 MiB 配置启动 cgroup 峰值约 637 MiB，最终给 768 MiB 容器上限留余量，堆仍是 256 MiB。
4. 两个 Java 容器用可写 /tmp 作为 user.home，并关闭 Nacos 默认独立文件日志配置，兼容只读根文件系统。

官方镜像首次拉取慢，尝试了已核对与官方 amd64 manifest 摘要相同的镜像源，但 blob 不可用；最终由官方 Docker Hub 拉取成功。`image-digest-comparison.json` 仅记录比对过程，实际运行镜像来自官方，见 jvm-and-swap.txt 中 RepoDigests。

这不是压测或长时间容量测试；没有整机重启。swap 有存量使用，不能声称完全不使用 swap。密码、管理员 accessToken、业务 JWT 和测试用户密码不保存在此目录。

配置及运维说明：`deploy/compose/small-server/README.md`。本证据目录按当前约定被忽略，尚未提交 Git 测试分支。
