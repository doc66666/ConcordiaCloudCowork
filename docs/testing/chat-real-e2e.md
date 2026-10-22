# Rust Chat 真实接口联调

范围：真实 Java Core + Rust Chat + PostgreSQL + Redis，通过 HTTP 验证业务闭环和故障恢复。不开浏览器、不发压、不使用 Core 替身。脚本为 [real-e2e.mjs](../../backend/services/chat-service/scripts/real-e2e.mjs)。

## 环境与运行

Windows 开发环境，Node 22+、JDK 21、Maven、Rust/MSVC；WSL 内已有 PostgreSQL 容器和 `redis:8.10.1-alpine` 镜像。默认使用 `FedoraLinux-43`、`concordia-cloud-cowork-local-postgres-1`、PG `127.0.0.1:15432`。脚本使用 `core_app` 创建临时库，需 CREATEDB 权限；默认密码 `123456` 只适用于本地开发，可用 `POSTGRES_PASSWORD` 覆盖。

先在 WSL root 启动现有 PG，不修改业务库：

```powershell
wsl -d FedoraLinux-43 -u root -- systemctl start docker
wsl -d FedoraLinux-43 -u root -- bash -lc 'cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local && docker compose up -d postgres'
```

在仓库根目录构建，然后运行（下列运行时路径按本机配置替换）：

```powershell
$env:JAVA_HOME='D:\Corretto\jdk21.0.12_9'
& 'D:\apache-maven-3.9.12\bin\mvn.cmd' -pl backend/services/core-service -am '-Dmaven.test.skip=true' package
if ($LASTEXITCODE -ne 0) { throw 'Core build failed' }
$env:CARGO_BUILD_JOBS='2'
& 'C:\Users\51487\.cargo\bin\cargo.exe' +1.99.0 build --locked --manifest-path backend/services/chat-service/Cargo.toml
if ($LASTEXITCODE -ne 0) { throw 'Chat build failed' }
$env:CHAT_TEST_JAVA="$env:JAVA_HOME\bin\java.exe"
# 可选：使用已登录 CLI 的现有 4 个基础用例；不修改云端接口或上传报告。
$env:APIFOX_CLI_ENTRY='D:\nodejs\node_global\node_modules\apifox-cli\bin\cli.js'
& 'D:\nodejs\node.exe' backend/services/chat-service/scripts/real-e2e.mjs
if ($LASTEXITCODE -ne 0) { throw 'Real integration failed; inspect summary.json' }
```

其他可选覆盖：`CHAT_TEST_WSL_DISTRO`、`CHAT_TEST_PG_CONTAINER`。Apifox 项目 `8870982`、环境 `49274588`、4 个用例 ID 固定在脚本里；换账户/项目时必须先核对，不冒用环境。未设置 CLI 路径会记录跳过，不能称为 11 项全部完成。

先构建最新源代码再运行。摘要记录 Git SHA、工作区状态及实际 JAR/EXE 的 SHA-256；Git SHA 本身不能证明旧二进制已经重建。

## 资源、数据与清理

- 8080、8092、16381 必须空闲；脚本拒绝占用，不杀其他应用。只停止自己创建的 Java/Rust 进程。
- Java `-Xmx320m`、直接内存上限 96 MiB、2 个可见 CPU、连接池 4。堆/直接内存限制不是进程 RSS 上限。
- 独立 Redis 容器 96 MiB、0.5 CPU，Redis maxmemory 32 MiB；不用持久卷。
- 新建随机 `ccw_chat_e2e_<runId>_core/chat` 两个库，分别执行真实迁移；真实注册 3 个测试账号。RSA 密钥、用户密码和服务 token 临时生成，不使用开发 JWT 私钥。
- 停机测试真实终止并重启 Rust；最后真实终止 Core，验证 Chat 返回 503 而非绕过授权。Nacos、RocketMQ 关闭，不覆盖它们的链路。
- 每个 HTTP 请求和等待有超时。除 4 个 Apifox 用例外，主场景约 73 次应用请求（轮询次数可能略变），不是并发容量测试。`elapsedMs` 仅是场景耗时。
- finally 删除仅本次创建的两个库、Redis 容器和临时密钥，并记录清理结果。临时数据库属于可丢弃测试数据；业务库不受影响。诊断日志留在被 Git 忽略的 `target/real-e2e-<runId>/`。
- 脚本不会停止整套 Docker/WSL；操作者若专门为测试启动，可在结束后恢复原状态。强制终止 Node/操作系统崩溃可能跳过 finally，此时按摘要中的 runId 精确核查，不能按前缀批量删库。

## 场景与验收

| 场景 | 核验内容 |
| --- | --- |
| 注册登录 | Core 真实签发 JWT，`/auth/me` 确认身份 |
| 私聊与重试 | 双向打开同一会话；消息真实落库；相同发送 ID 去重；改正文 409；第三人 403 |
| 认证边界 | 伪造/过期 token 401；内部接口同时要求用户身份和服务凭据 |
| 邀请闭环 | 同事务 Outbox → Rust 卡片 → 接受 → 群权限，重复接受不重复成员 |
| 投递幂等 | 相同事件重投不增加卡片；相同 ID 不同内容 409 |
| 状态流转 | 拒绝/过期/撤销后不能接受；不存在的受邀账号 404 |
| 成员移除 | 后续群读写立即 403，私聊不受影响 |
| Chat 故障 | 停机期间保留事件；重启后最终 DELIVERED、仅一张卡片、历史不丢 |
| 注销 | 原 Bearer 后续聊天 401，原 Refresh Cookie 401 |
| Apifox | 已有注册/登录参数校验、匿名 me、health 共 4 项、8 条断言；读 JSON 验证无失败/待执行 |
| Core 故障 | Chat 读写 503，不降级成放行 |

通过条件：退出码 0、所有计划场景 passed、Apifox 无失败、`cleanupErrors=[]`。没有证明跨服务授权和写入全局原子；授权已通过的在途请求仍可能完成。

## 记录规则

2026-10-22 首次运行在 Chat 停机阶段被测试脚本误判失败：Windows 信号退出使 `exitCode=null`、`signalCode` 非空；修复为同时判断二者后全量通过。保留首次失败和后续通过记录，不把首次失败算成业务通过。

源码/通用脚本在 `backend/development`，本轮结果在 `backend/testing-chat-e2e-20261022`。结果记录初始开发基线、冻结源码 SHA、构建产物哈希、进程退出码、失败尝试和清理证据。Apifox 完整本地报告可能包含环境变量，归档只保留结果统计、失败信息和原文件哈希，不上传账户/环境变量或凭据；不是伪装成未经处理的完整原始报告。
