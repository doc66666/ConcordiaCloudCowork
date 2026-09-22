# 本地基础设施

所有命令在 `FedoraLinux-43` WSL 中以 `root` 执行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
systemctl start docker
docker compose up -d
docker compose ps
```

这台机器会在最后一个 WSL 前台会话退出后自动关闭发行版，因此开发期间请保留这个 WSL 终端窗口；关闭 WSL 会同时停止 Docker 与所有容器。

本机端口：

- PostgreSQL：`localhost:15432`
- Redis：`localhost:16379`
- Nacos client/API：`localhost:18848`
- Nacos gRPC：`localhost:19848`
- Nacos console：`http://localhost:18080/index.html`

PostgreSQL 使用主机端口 `15432`，避免与 Windows 上已有的 PostgreSQL `5432` 冲突；容器内部仍使用标准端口 `5432`。

本地开发环境的 PostgreSQL 和 Redis 密码统一为 `123456`。这些简单密码只能用于本机开发环境。

Redis 使用固定镜像 `redis:8.10.1-alpine`，开启 AOF，并使用 `noeviction` 让容量问题显式失败。Redis 只保存限流、短时缓存和一次性 ticket 等可过期数据，不保存用户、refresh session 或权限事实。

`local` profile 会通过 Flyway 写入两个本地开发用户。两个账号的密码都是 `DevPass123!`：

- `alice@concordia.local`：正常账号。
- `disabled@concordia.local`：禁用账号，用于登录失败分支。

种子数据位于 `src/main/resources/db/local`，其他环境不得把该目录加入 Flyway locations。

Nacos 3 的服务端 readiness 地址是 `http://localhost:18848/nacos/v3/admin/core/state/readiness`。

在 IDEA 的 `CoreServiceApplication` Run Configuration 中启用 `local` profile，并配置：

```text
SPRING_PROFILES_ACTIVE=local
POSTGRES_PASSWORD=123456
REDIS_PASSWORD=123456
NACOS_DISCOVERY_ENABLED=true
NACOS_SERVER_ADDR=localhost:18848
```

应用启动后检查 `http://localhost:8080/actuator/health`，总状态、`db`、`redis` 和 `discoveryComposite` 都应为 `UP`。

停止容器但保留 named volume：

```bash
docker compose down
```

不要日常执行 `docker compose down -v`，它会删除 PostgreSQL、Redis 与 Nacos 的本地数据。

当天结束时，在 WSL root 终端执行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose down
systemctl stop docker.socket docker.service containerd.service
exit
```

随后在 Windows PowerShell 执行：

```powershell
wsl --shutdown
```
