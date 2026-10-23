# Chat Service：最小 Rust 聊天

2026-10-23 当前实现。一个 Cargo crate、一个 HTTP 进程、一个独立逻辑数据库。它不是 Maven 子模块，不替换 Java Core / collaboration，也不改 Yjs 更新协议。

## 现在有什么

- 两个已注册用户按邮箱打开唯一私聊，发送文本、读取历史。
- 每个空间一个群聊；当前有效空间成员均可聊天，包括 VIEWER。新成员可看入群前历史。没有第二份群成员表。
- Core 创建邀请时，同事务写 `core.chat_delivery`；后台投递 Rust，生成双方私聊里的邀请卡片。
- 卡片支持接受、拒绝、查看实际状态。邀请本体仍在 Core；拒绝新增 `DECLINED` 状态。过期、撤销、非接收人、重复点击仍由 Core 校验。
- 文档恢复为 `DEGRADED` 或 `FAILED` 后，可靠投递空间群聊系统卡片；不增加通知中心或推送通道。
- 浏览器同源入口 `/api/v1/chat/**`，消息每 3 秒补拉、私聊列表每 5 秒刷新；隐藏页面暂停，出错退避。只有打开聊天页面才拉取，消息离线时仍持久保存。

**刻意不做**：WS、SSE、Nacos/RocketMQ Rust SDK、消息总线、连接路由、已读/未读计数、文件/语音/附件、自建群、好友体系。本版不是“瞬时送达”的 IM，也不宣称高并发/高可用验收。页面显示用户 ID，暂未增加用户资料聚合接口。

## 恢复结果通知（2026-10-23）

数据流：Collaboration 恢复事务写 `document_recovery.notification_pending` → 独立后台线程调用 Core → Core 确认文档的空间归属并提交现有 `chat_delivery` → 现有发送器向 Rust 投递 → Chat inbox 与群聊卡片同事务保存 → 打开群聊的前端按原有轮询显示。

- `DEGRADED`：从可用持久化数据恢复，可能缺少部分修改；提醒检查正文、保留草稿。`FAILED`：自动恢复未完成；提醒保留草稿、联系管理员，不伪称文档已恢复。正常恢复 `RESOLVED` 和取消 `CANCELLED` 不发卡片。
- Core 内部入口 `POST /internal/v1/documents/{documentId}/recovery-notification`，必须带 `X-Internal-Service-Token`，请求仅含 `{recoveryId,status}`。浏览器 JWT 不能代替服务凭据。空间 ID 不由调用方指定；文档已删除时确认并跳过，不无限重试不存在的通知对象。
- Core 返回 `accepted=true` 表示**已耐久接手**（或已删除文档无需通知），并非 Chat 已接收/用户已读。Collaboration 此时清除 pending，写 `notification_handed_off_at`。Core 只有在 Chat 保存成功后才标 `DELIVERED`。两个服务的职责交接均可在响应丢失后安全重试。
- 复用现有事件入口，类型 `DOCUMENT_RECOVERY_COMPLETED`；`eventId = recoveryId`。载荷仅含稳定 ID 和状态，不发送正文、邮箱、内部错误堆栈或可执行代码。Core 同 ID 不同载荷拒绝覆盖；Rust 保留 typed payload hash 校验。旧邀请的序列化/去重 hash 未改变。
- 卡片 `kind=document_recovery,schemaVersion=1,data={recoveryId,documentId,workspaceId,status},actions=[]`，`senderId="0"` 明确代表系统，不冒充空间所有者。普通用户仍只能发文本。前端固定渲染只读卡片，说明这是历史恢复结果，不代表当前实时健康状态。
- Collaboration 每秒领取最多 4 条（`app.document-log.notification-interval-ms` 可配置为 100–60000ms），租约 60 秒；Core 沿用每秒 4 条、租约 30 秒。`SKIP LOCKED` + claim token 防止并行领取冲突和过期领取者覆盖结果，网络调用不持有 SQL 事务。重试间隔 5/20/45/…/300 秒，恢复通知不因达到 12 次而静默终止；邀请原有最多 12 次规则不变。永久配置错误仍需运维修正，不会靠重试自行消失。
- 观察 Collaboration 的 `notification_pending/notification_attempts/notification_error/notification_handed_off_at` 和 Core `chat_delivery.status/attempts/last_error/next_attempt_at`。pending 清零不等于全链路完成，需继续看 Core 的 DELIVERED；发送器按原配置 `CHAT_DELIVERY_ENABLED=true` 启用。日志只记事件 ID、次数和异常类型，不记录凭据或正文。
- Chat 保持原有群权限复核；离线成员稍后可读，新成员可以看到历史，已移除成员不能再读取。没有额外 WebSocket/全局弹窗/逐人已读回执；没打开聊天页时不会即时弹出通知。

升级时先部署含 `0002_recovery_card.sql` 的 Chat，再部署 Core，最后 Collaboration（启动自动补齐通知租约列）；旧的待通知终态行会被领取。不要删除未交接的恢复行或尚未送达的 Core outbox；归档/保留策略不在本轮扩大实现。

功能结果：真实两用户链路 14/14（包含真实冷恢复卡片、Chat 停机补发、双段确认丢失/过期租约去重、撤权）。详细证据与边界见[两用户验收](../../../docs/testing/two-user-journey.md)。没有压测。

## 数据与权限怎么走

```text
浏览器 POST 文本 → Rust → Core 校验 Bearer JWT / 黑名单 / 当前权限
                         ↓ 通过后
                   Chat PG 短事务：会话行锁 → 去重 → seq+1 → 消息入库 → COMMIT
                         ↓
                   HTTP 成功（其他用户按 afterSeq 补拉）

Core 创建邀请 + chat_delivery（同一事务）
  → 后台领取、事务外 HTTP 投递
  → Rust inbox 去重 + 卡片入库（同一事务）
  → 返回 accepted → Core 标记 DELIVERED
```

最小化选择：Rust **不再自建 JWT/Redis 黑名单实现**，将原 Bearer 通过固定内部接口交给现有 Spring Security。该接口还要求独立服务 token，不能靠 `userId` 参数冒充。Core 已有身份缓存继续复用；群权限每次通过 Core 当前成员 SQL 复核，Rust 不缓存授权。

代价：每个聊天请求多一次 Core HTTP；群读写多一次成员查询。Core 不可用时聊天返回 503，界面保留草稿。这是本版可理解的耦合与可用性边界，不是吞吐最优设计；**没有改动或添加 Yjs 每增量查 SQL**。以后确需优化，再将验签/黑名单下沉 Rust，并设计有版本与失效机制的群权限缓存。当前不承诺“撤权与跨服务写入全局原子”：已经通过授权的在途请求可能完成；后续请求重新校验。

Chat PG 三张表：

| 表 | 作用 |
| --- | --- |
| `chat_conversation` | UUID；私聊两人规范排序后唯一，或 workspace ID 唯一；会话内 `last_seq` |
| `chat_message` | `(conversation_id,seq)` 主键；sender + clientMessageId 唯一；JSONB 正文 |
| `chat_event_inbox` | 内部 eventId 去重及规范化 payload hash；重复 ID 不同内容返回 409 |

会话行锁使同一会话的序号分配按事务提交顺序串行，失败回滚不占序号；不是用全库自增 ID 冒充已提交游标。发送成功必须已提交，响应丢失原样重试返回同一消息；相同 clientMessageId 改正文返回 409。浏览器不能只凭发送响应推进拉取游标，否则会跳过同时到达的其他人消息。

群聊没有“加入/退群消息丢了导致权限永久错误”的同步问题：Core 中有效成员就是群成员。成员离开后新读写被拒绝；之前已读到本地的历史无法远程收回。

## 卡片按钮契约

```json
{
  "type": "card",
  "schemaVersion": 1,
  "kind": "workspace_invitation",
  "data": {
    "invitationId": "e5cc7104-6467-4f19-9ac6-a7b10bbf12e0",
    "workspaceId": "42",
    "workspaceName": "示例空间",
    "recipientId": "8",
    "expiresAt": "2026-10-23T00:00:00Z"
  },
  "actions": ["ACCEPT_INVITATION", "DECLINE_INVITATION"]
}
```

这是**声明式数据**，不是函数或可执行 HTTP 描述。前端根据白名单 `kind + schemaVersion` 选组件，固定动作映射到 Core 的 POST 接口；不能执行消息中的 URL、HTTP 方法、JS、HTML。当前卡片组件按已支持的 kind 固定渲染两个动作，`actions` 是协议声明，不是动态执行清单。实际接收人和状态再从 Core 获取，按钮是否显示不充当后端授权。未知类型只读降级。

以后新增告警/任务卡片，只扩充内部事件校验和前端对应组件；不需要“消息里写代码”。普通用户消息 API 只接收 `text`，不能伪造邀请卡片。展示文字可能是历史快照，邀请状态以 Core 为准；手动刷新状态或点击后重新加载，不为每张卡片常驻轮询。

## HTTP 契约

所有公共成功响应 `{code:"OK",message:"success",data:...}`；Chat 的 bigint ID/seq 输出字符串，UUID 也是字符串。JSON 请求最多 32 KiB，文本最多 4000 Unicode 字符，历史每页固定最多 50 条。

| 接口 | 输入 / 返回 data |
| --- | --- |
| `POST /api/v1/chat/direct` | `{email}` → 会话；只允许已注册有效用户，不允许自己私聊 |
| `GET /api/v1/chat/conversations?offset=0` | 私聊列表，最多 50 条；空间群聊通过空间入口进入 |
| `POST /api/v1/chat/workspaces/{workspaceId}` | 无正文 → 空间唯一群会话 |
| `POST /api/v1/chat/conversations/{id}/messages` | `{clientMessageId:UUID,text}` → 已提交消息；首次与重复均 200 |
| `GET /api/v1/chat/conversations/{id}/messages` | 不带游标：最近 50 条，按 seq 升序返回 |
| 同上 `?afterSeq=...` | 增量升序；若满 50 条继续补拉 |
| 同上 `?beforeSeq=...` | 更早一页，返回仍升序；不能与 afterSeq 同用 |
| Core `GET /api/v1/invitations/{id}` | 邀请详情，仅邀请人与接收人可读，过期 PENDING 显示 EXPIRED |
| Core `POST /api/v1/invitations/{id}/decline` | 无正文 → boolean；接收人才能拒绝，重复拒绝 true |
| Core 原有 `POST /api/v1/invitations/{id}/accept` | 无正文 → boolean；不改变原接受逻辑 |

401 登录无效；403 会话/群权限不足；409 重试 ID 内容冲突；400/422 参数不合法；413 正文过大；503 依赖异常、超时或在途请求满。页面暂存最多 500 条消息，不把无限历史装进内存。暂无按用户反垃圾限流，不适合直接公网开放。

内部接口只走可信网络，不经前端代理暴露：

- Core `GET /internal/v1/chat/context?workspaceId=...&email=...`：原用户 Bearer + `X-Internal-Chat-Token`；可选参数用于特定检查，不接受客户端指定 userId。
- Chat `POST /internal/v1/events`：`X-Internal-Chat-Token`；仅接收有类型的邀请创建事件。成功 200 且 `data.accepted=true` 表示 inbox+卡片已提交。

Core outbox 每次原子领取最多 4 条、租约 30 秒、单独调度线程、HTTP 超时 2 秒；接收成功但确认失败会重投，Rust 幂等处理。失败按 `min(300, attempts²×5)` 秒退避，12 次失败进入 `FAILED`，不会无限快速重试。投递默认关闭时只积压 PENDING。排查：

```sql
SELECT event_id, status, attempts, last_error, next_attempt_at FROM core.chat_delivery
WHERE status <> 'DELIVERED' ORDER BY created_at LIMIT 100;
-- 确认故障已排除后，只重试指定事件，不重写 payload/event_id：
UPDATE core.chat_delivery SET status='PENDING', attempts=0, next_attempt_at=now(), last_error=NULL
WHERE event_id = '要重试的UUID' AND status='FAILED';
```

## 本地启动（Windows 开发，WSL Docker 存储）

本次已创建本地角色 `chat_app`、独立库 `concordia_chat` 和 `concordia_chat_test`，没有修改旧数据库密码。新机器先运行步骤 1。默认密码 123456 **仅本地**。

1. WSL root 内，使用已有 PG/Redis 容器，不新增一台 PG：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose up -d postgres redis
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U core_app -d postgres < init-chat.sql
```

2. 生成一次独立开发 token（例如 PowerShell `[guid]::NewGuid().ToString('N')`），在 **Core 的 IDEA Run Configuration 环境变量**填相同值：

```text
CHAT_INTERNAL_TOKEN=<同一个至少32字符的token>
CHAT_DELIVERY_ENABLED=true
CHAT_BASE_URL=http://127.0.0.1:8092
```

Core 继续用 `local` profile，Nacos 按现有配置开启或关闭。启动 Core 时 Flyway 自动执行 V007，不修改历史迁移文件。已有的旧邀请不会自动补卡片：只投递此次升级后创建的邀请。

3. Windows PowerShell 启动 Rust（本机已有 Rust/MSVC；toolchain 固定 1.99.0）：

```powershell
cd D:\ConcordiaCloudCowork\backend\services\chat-service
$env:DATABASE_URL='postgres://chat_app:123456@127.0.0.1:15432/concordia_chat'
$env:CORE_BASE_URL='http://127.0.0.1:8080'
$env:CHAT_INTERNAL_TOKEN='<与Core相同的token>'
$env:CARGO_BUILD_JOBS='2'
cargo run --locked
```

默认监听 `127.0.0.1:8092`，`GET /health` 检查 Chat DB 连接，不等于 Core/鉴权已健康。第一次启动迁移 Chat 三张表；`.env.example` 是变量说明，不会自动加载。Rust 只需聊天库权限，不访问 Core 私表，不持有 JWT 私钥。

4. 重启 Vite 后打开“聊天与邀请”。开发代理先匹配 `/api/v1/chat` 到 8092，其他 `/api` 到 Core。选中空间后点“聊天与邀请”，可进入群聊，也可输入邮箱创建编辑者邀请。用两个浏览器身份演示。

Dockerfile 提供 Linux release 打包入口（此次未构建 Docker 镜像）。容器部署把 `CORE_BASE_URL`、`DATABASE_URL` 改成实际容器 DNS/宿主地址，不能继续用容器内的 127.0.0.1 指向别的容器。生产反向代理只开放 `/api/v1/chat/**`，内部事件接口限制来源并使用 TLS，替换默认数据库密码。Rust release 的 SIGTERM 停止见代码；不在此阶段承诺生产可用。

## 验证与明确未验证项

2026-10-22：Rust `cargo check/clippy -D warnings` 通过，2 项单测 + 1 项真实 PostgreSQL HTTP 契约测试通过（Core 使用受控替身）；Core 定向 26 项测试通过，包括邀请单测、内部鉴权控制器、真实 PG V001–V007 / MyBatis 租约 / HTTP 重试；前端 48 项测试、类型检查、生产构建通过。命令：

```powershell
# chat-service 目录；隔离测试库，不接受业务库 URL
$env:CHAT_TEST_DATABASE_URL='postgres://chat_app:123456@127.0.0.1:15432/concordia_chat_test'
cargo test --locked -- --include-ignored

# 仓库根目录，Java 21 / Maven 在 PATH 时
$env:CHAT_TEST_JDBC_URL='jdbc:postgresql://127.0.0.1:15432/concordia_chat_test'
$env:CHAT_TEST_DB_USER='chat_app'
$env:CHAT_TEST_DB_PASSWORD='123456'
mvn -pl backend/services/core-service '-Dtest=ChatSqlIntegrationTest,InternalChatControllerTest,WorkspaceInvitationServiceImplTest' test

# frontend/web
npm test
npm run build
```

上述定向测试创建的消息/邀请数据回滚或清理；隔离库保留迁移结构以便复验。Java 测试需使用 `127.0.0.1`，本机 `localhost` 在一次 WSL 转发检查中连接拒绝。

2026-10-22 补充真实接口联调：实际 Core JWT/Redis、Rust 和 PostgreSQL 共同运行，11 个场景通过，覆盖私聊、邀请接受/拒绝/过期/撤销、卡片幂等、撤权、注销、Chat 停机恢复和 Core 不可用时拒绝授权。其中包含现有 Apifox 4 个用例、8 条断言。仅测试工具的 Windows 进程退出判定需要修复，没有因此修改后端业务。复跑命令、资源边界与归档规则见[真实联调说明](../../../docs/testing/chat-real-e2e.md)。该脚本每次创建全新临时数据库和 Redis，结束后删除它们，不复用业务数据。

**仍未验证：浏览器交互、生产容器镜像运行、多节点、Nacos/MQ 全链路、压测或 Java/Rust 性能对比。**这次是有界功能测试，没有吞吐或内存节省的实测结论。

## 为什么不照搬 Telegram/QQ 的规模

Telegram 普通 Cloud Chats 在服务端保存历史；Secret Chats 是不同机制，不能据此说 Telegram 只转发不存储。[Telegram 隐私政策 3.3.1/3.3.2](https://telegram.org/privacy#3-3-your-messages)

Telegram 官方协议明确使用多个数据中心和接入点，客户端也通过状态与差量补齐更新。[数据中心](https://core.telegram.org/api/datacenter)、[更新同步](https://core.telegram.org/api/updates)

QQ 当前内部服务拆分不能由公开功能可靠推断。腾讯云 IM 公开的历史漫游能力可作产品机制参考，但不是 QQ 内部架构证明。[腾讯云 IM 消息历史](https://intl.cloud.tencent.com/zh/document/product/1047/33524)

“一个聊天微服务”和“只运行一个实例”是两回事。我们先一个 Rust 实例，接受重启期间不可用；以后需要高可用可运行相同二进制的多个副本共享一个 Chat PG，无须再拆成接入/路由/消息/群组四个服务。当前无长连接和本机消息事实，多实例不需要内存会话广播；但还未验证多副本部署，不标成已支持集群。未来加 WS 提示再考虑 LISTEN/NOTIFY 或 Redis 通知，并保留游标补拉。
