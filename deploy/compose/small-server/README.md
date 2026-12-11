# v1.0.0 单机部署：从源码到工作台

当前 `main` 的 Agent 已增加渐进式记忆、原图恢复和上下文预算，见[最新实现与真实验收](../../../docs/agent-context-and-web.md)。下文固定 `v1.0.0` 标签的首次部署教程仍保留原意；当前 `main` 的模型配置（含用户自己填写的 Key）按账号保存在本机浏览器，刷新会沿用，可在设置清除，不在服务器代存。

适用：**Linux x86_64、Ubuntu 24.04 / Docker Engine + Compose v2**。Windows 可在 WSL 构建，云服务器运行 Linux。Core、Collaboration、Rust Chat、TS Codec 各一个实例，保留 Nacos、RocketMQ、Redis、MinIO；三个业务数据库共用一个 PostgreSQL 进程。

## 1. 准备环境

| 项目 | 要求 |
| --- | --- |
| 运行机器 | 建议 4 vCPU、4 GiB 内存起步、15 GiB 可用磁盘，预留 swap 缓冲启动峰值；8 GiB 更从容。4 GiB 适用于少量用户演示，不代表并发容量。 |
| 构建机器 | 推荐 8 GiB 内存、25 GiB 可用磁盘；可在另一台 Linux/WSL 机器构建，再传包到服务器。 |
| 网络 | 可下载 Docker/Maven/npm/crates 依赖；公网只开放 SSH 与 TCP 80/443，不能公开中间件/内部端口。 |
| 域名 | 推荐解析到服务器 IP 的域名；只有 IP 时见 §5。 |
| 基础工具 | git、Python 3、OpenSSL、curl、Docker Engine、Compose v2；HTTPS 使用 Caddy。 |

Docker 安装用[官方 Ubuntu 步骤](https://docs.docker.com/engine/install/ubuntu/)，包含 `docker-compose-plugin`。确认 `docker version`、`docker compose version` 成功。构建和运行使用容器内 Java/Node/Rust，宿主机不必安装 JDK。

2026-11-30 同结构部署曾在约 3.7 GiB 内存机器完成双人功能和容器停启检查；启用 Nacos 后采样最低可用约 1.1 GiB，存在少量已用 swap。容器上限相加可能超过物理内存，采样不是持续负载承诺。那次源码为 `8eadfc0`，不是 v1.0.0 全栈复测；见[测试索引](../../../docs/testing/README.md)。

## 2. 构建并传输发布包

在干净的 Linux x86_64 / WSL checkout 执行：

```bash
git clone https://github.com/doc66666/ConcordiaCloudCowork.git
cd ConcordiaCloudCowork
git switch --detach v1.0.0
bash deploy/compose/small-server/build-release.sh
```

脚本检查源码未修改，按 Java → 前端 → Codec → Rust 顺序构建，Rust 单线程，不启动业务服务。首次编译较慢，脚本显示具体阶段。产物是 `.release/concordia-<完整提交号>-linux-x86_64.tar.gz`；终端输出 SHA-256，包内清单记录源码 SHA 和全部文件哈希。失败不要安装半成品；重试可使用新 checkout，或把旧的同提交输出目录移走。

使用锁文件，不自动升级依赖。模块内部暂保留 0.1.0-SNAPSHOT/npm 版本供既有开发工具使用，**整体发行版本以 Git 标签和根目录 VERSION 为准**。

包包含两份 JAR、Linux Chat 二进制、Codec/前端产物、部署文件和 LICENSE，不含密码、私钥或业务数据。在构建机器：

```bash
scp .release/concordia-实际提交号-linux-x86_64.tar.gz user@your-server:/tmp/
```

服务器上先对比 `sha256sum` 与构建机输出，再解压。以下命令进入 root shell，修改 PACKAGE 为实际文件：

```bash
sudo -i
PACKAGE=/tmp/concordia-实际完整提交号-linux-x86_64.tar.gz
mkdir -p /opt/concordia/releases/v1.0.0
tar -xzf "$PACKAGE" -C /opt/concordia/releases/v1.0.0
chmod -R a+rX /opt/concordia/releases/v1.0.0
```

## 3. 首次生成配置和密钥

把域名改为你的真实域名，不带协议、端口或斜杠：

```bash
python3 /opt/concordia/releases/v1.0.0/deploy/prepare.py \
  --host collab.example.com --release /opt/concordia/releases/v1.0.0 --check
python3 /opt/concordia/releases/v1.0.0/deploy/prepare.py \
  --host collab.example.com --release /opt/concordia/releases/v1.0.0
```

`--check` 只验证域名格式和产物哈希。正式运行生成 root 600 的 `/opt/concordia/shared/runtime.env`、3072 位 RSA JWT 密钥、配置/运维脚本和 current 链接。发现已有配置、密钥或 current 时停止，不会覆盖它们。初始化若中断，先检查已生成的文件，不要重置现有数据库或盲目重建密钥。

[.env.example](.env.example) 中的值按下表注入，不需要改 Java 源码：

| 配置 | 用途 |
| --- | --- |
| PUBLIC_HOST | HTTPS、WSS、JWT issuer 和 WS Origin 使用的主机名。 |
| RELEASE_DIR / SHARED_DIR | current 产物目录和持久配置目录。 |
| POSTGRES_ADMIN_PASSWORD / CORE_DB_PASSWORD / COLLAB_DB_PASSWORD / CHAT_DB_PASSWORD | 管理员和三个业务角色密码，分别随机生成。 |
| REDIS_PASSWORD | 需要 Redis 的应用共享，统一注入。 |
| INTERNAL_SERVICE_TOKEN | Core 与 Collaboration 的内部调用凭据，发送/接收两端相同；不是用户 JWT。 |
| CHAT_INTERNAL_TOKEN / YJS_CODEC_TOKEN | 独立的聊天投递和 Codec 调用凭据。 |
| FILE_STORAGE_ACCESS_KEY / FILE_STORAGE_SECRET_KEY | MinIO 账号；桶由 Core 创建，文件走授权后的 Core 接口。 |
| NACOS_AUTH_TOKEN / NACOS_AUTH_IDENTITY_* | Nacos 签名与服务身份配置。 |
| NACOS_ADMIN_PASSWORD | 首次管理员初始化密码；单改环境变量不能重置已有管理员密码。 |

所有服务 token 一次生成、重启沿用，不是每次随机启动参数。JWT 私钥只挂载 Core。刷新 Cookie 使用 Secure/HttpOnly；浏览器 Agent 的模型 Key 由用户自己填写，不在服务器环境文件中。

Nacos 沿用私网客户端发现模式 `NACOS_AUTH_ENABLE=false`，控制台/Admin API 鉴权另行使用默认机制；Nacos 只映射 loopback。跨机器部署需另配客户端鉴权和网络隔离，不能直接对公网开放 18848。

## 4. 初始化并启动

```bash
/opt/concordia/bin/first-start.sh
```

顺序：PG/Redis/MinIO/Nacos/MQ 健康 → Nacos 管理员初始化并验证登录 → 创建 permission-events topic 和 ccw-permission-collab-concordia-single 消费组 → 四个业务服务 → 健康检查。已有管理员时验证密码，不重置；中途失败看日志修正后可重跑启动脚本。

空 PG 卷首次创建 concordia_core / concordia_collab / concordia_chat 和三个角色，在 Core 库安装 ltree；应用迁移建表。已有卷不会重跑初始化，修改环境中的数据库密码也不会自动改变已有角色密码。

```bash
/opt/concordia/bin/ccw-compose ps
/opt/concordia/bin/health.sh
/opt/concordia/bin/ccw-compose logs --tail 100 core collaboration chat codec
docker stats --no-stream
free -m
df -h /
```

端口全部 loopback：Core 8080，Collaboration HTTP 8081 / WS 8082，Chat 8092，Codec 18090，PG 15432，Redis 16379，S3 19000，MQ 18081/10911，Nacos 18080/18848/19848。Nacos gRPC 是服务端口加 1000：18848 → 19848，不能只映射前者。

## 5. HTTPS 与开机启动

按[Caddy 官方 Ubuntu 安装说明](https://caddyserver.com/docs/install#debian-ubuntu-raspbian)安装官方包，确认 /usr/bin/caddy 和 caddy 用户存在。官方包默认启动 caddy.service；在**专用服务器**上用以下项目 unit 接管。若已有其他网站，不要停它，应将本项目路由合入已有代理。

```bash
systemctl disable --now caddy
mkdir -p /etc/concordia
cp /opt/concordia/compose/Caddyfile /etc/concordia/Caddyfile
printf 'PUBLIC_HOST=collab.example.com\n' > /etc/concordia/public.env
cp /opt/concordia/releases/v1.0.0/deploy/concordia-https.service /etc/systemd/system/
cp /opt/concordia/releases/v1.0.0/deploy/concordia-stack.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now concordia-stack concordia-https
curl -I https://collab.example.com/
```

域名与 §3 一致。Caddy 自动申请/续期证书：/api/v1/chat/* → Rust，其余 /api/* → Core，/realtime → Netty，其余静态前端。/internal/*、/actuator/* 公网返回 404。证书放 /var/lib/concordia-proxy；保留其数据、证书机构出站访问及 80/443。

**只有公网 IPv4**：用支持 ACME IP shortlived profile 的 Caddy（旧部署验证 2.11.7），用发布包 deploy/Caddyfile.ip 替代 /etc/concordia/Caddyfile，PUBLIC_HOST 填公网 IP。短期证书依赖自动续期，优先域名。HTTP 不是完整替代，安全上下文与 Secure Cookie 需要 HTTPS。

Nacos 控制台用 SSH 隧道，不开放安全组端口：

```bash
# 你的电脑上执行并保持终端打开
ssh -N -L 127.0.0.1:28080:127.0.0.1:18080 user@your-server
# 浏览器 http://127.0.0.1:28080 ，账号 nacos
```

管理员在服务器私下查看 runtime.env 的密码项，不贴到截图/issue。正常应有 core-service、collaboration-service 各一个健康实例。

## 6. 首次功能自验

1. HTTPS 页面注册两个不同邮箱的账号，无默认线上账号；创建空间。
2. 邀请另一个已注册邮箱；对方在聊天卡片接受邀请。
3. 两端打开同一个实时文档，各输入文字，观察同步和光标，刷新后正文保留。
4. 上传 MD/TXT/CSV 并编辑保存，重新打开；只读成员不能保存。文件上限 10 MiB，见[编辑边界](../../../docs/file-editing.md)。
5. 改角色/移除成员，确认实时连接失效、后续访问拒绝，覆盖 MQ/Outbox。
6. 可选打开空间助手，配置自己的模型 Base URL、模型名、Key。接口需 OpenAI 兼容、支持流式/tool calling 且允许浏览器 CORS；刷新保留历史，不保留 Key。

MCP stdio 桥接在**用户电脑**运行，不是将本机命令桥接公开部署到服务器；见[扩展教程](../../../docs/agent-extensions.md)。

## 7. 日常运维、备份、升级

```bash
systemctl stop concordia-https concordia-stack
systemctl start concordia-stack concordia-https
# 修改 env 后重建容器；restart 不会更新环境
/opt/concordia/bin/ccw-compose config --quiet
/opt/concordia/bin/ccw-compose up -d
```

不要执行 down -v；它会删除业务卷。卷名前缀 concordia-small_。备份脚本适用 rootful Docker 默认 /var/lib/docker/volumes；自定义 data-root/rootless 会拒绝运行，需先适配。

```bash
# 短暂中断业务，完成后自动拉起
/opt/concordia/bin/backup.sh
/opt/concordia/bin/health.sh
```

备份在 /opt/concordia/backups/<UTC时间>/，含三份 PG dump、Redis/MinIO/MQ/Nacos 数据、配置和私钥。有 COMPLETE 才算完整，将其复制到你控制的异机私有存储；证书目录另行备份。**不得上传公开 Git**。旧部署验证过导出与卷备份，本次未重新演练全量灾难恢复。

升级：备份 → 停止业务 → 新产物放新的 releases 目录 → prepare.py --check 验证 → 保留 shared 密钥密码、按发行说明比对配置 → ln -sfn /opt/concordia/releases/新版本 /opt/concordia/current → ccw-compose up -d --force-recreate → health 和用户流程。不要重新生成密钥。数据库迁移可能不向后兼容，回退 JAR 不等于回退数据库；需要成套恢复同一备份中的数据库、正文日志与文件。

## 8. 排错入口

| 现象 | 先检查 |
| --- | --- |
| 502 | journalctl -u concordia-https -n 80、应用健康和 Compose 日志。 |
| 注册失败 | PG 空卷初始化、core schema 迁移，而非仅看容器 Running。 |
| Nacos 无实例 | 18848/19848、线程数/内存，本配置 pids_limit=512，不要降到192。 |
| WS 失败 | PUBLIC_HOST、WSS 和 Origin 一致；Nacos 的 HTTP 地址不是 WS 地址。 |
| 撤权连接未断 | MQ topic/group、Core Outbox 和 Collaboration 消费日志。 |
| 上传失败 | MinIO 可达、桶初始化、大小限制，不要把内部 S3 endpoint 改成页面域名。 |
| Agent 失败 | 模型名、协议、tool calling 和 CORS；服务器没有代存模型 Key。 |
| OOM/磁盘不足 | docker stats / free -m / df -h，避免低配机同时构建和运行；不删除数据卷解围。 |

新增辅助脚本进行了语法、参数/清单和 Compose 配置检查；本次没有在空白云主机重装整套系统，没有压测。问题反馈附上脱敏版本和日志，见[贡献说明](../../../CONTRIBUTING.md)。
