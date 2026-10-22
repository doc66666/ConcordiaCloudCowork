# Rust 聊天服务：调研与最小实施计划

> 日期：2026-10-22；代码基线：`a2f237ed2529e95c11da80c061b20bcb7fe91de3`。
> 本文保留第一次调研方案。用户随后要求“尽可能小”，实际实施缩减为 HTTP 轮询、委托 Core 鉴权、文本/空间群聊/邀请卡片；未加入 WS、PG 通知、未读计数及系统恢复通知。**当前实现、接口与启动方式以 [Chat Service README](../backend/services/chat-service/README.md) 为准**；下文未实现部分仅是后续选项，不是现状或承诺。没有修改已有 Java/Yjs 实时链路，没有压测；后续实现与验证通过普通 Git 提交保存。

## 1. 目标和范围

新增一个独立 `chat-service`，完成文本私聊、空间群聊、邀请卡片、历史消息与基础未读状态、恢复异常的站内通知。Core 和 collaboration 继续使用 Java，Yjs codec 继续使用 TypeScript；不迁移已完成的 Java 实时协作系统。

现有代码尚待接通：Core 的 `WorkspaceInvitationServiceImpl` 创建邀请后的私信 TODO、接受邀请后的群聊 TODO、`WorkspaceMemberServiceImpl` 的退群 TODO，以及 collaboration 的 `DocumentRecoveryServiceImpl` 恢复通知 TODO。

不做：独立好友系统、自建任意群、图片/语音/附件、撤回/编辑消息、全文搜索、逐人已读回执、聊天 CRDT、分库分表、额外 Java 转发服务。界面只补必要功能，不重做整体视觉。

“完成”指这一个范围的产品闭环，不等于附件、搜索、生产高可用等全部远期设想完成。

## 2. 调研结论

### Rust 的收益和限制

Rust 用所有权机制管理内存，不依赖追踪式 GC；这提供了控制常驻内存和分配行为的条件，但不能推出任何具体吞吐或 RSS 提升。[Rust 官方说明](https://doc.rust-lang.org/book/ch04-01-what-is-ownership.html)

现有云端测试测的是 Java、Node 发压器、codec 和存储组成的系统，没有同功能 Rust 聊天对照，不能据此认定 Java 通信一定是主瓶颈。引入第三种语言会增加构建、依赖维护和排错成本；本次仅在尚未实现的聊天服务使用 Rust。

Axum 自带 HTTP/WebSocket 接入，可配置缓冲、帧和消息大小。当前文档的读缓冲默认 128 KiB，最大写缓冲默认不设上限，因此换 Rust 后仍必须显式约束资源，不能照搬示例默认值。[Axum WebSocket 配置](https://docs.rs/axum/latest/axum/extract/ws/struct.WebSocketUpgrade.html)

### 最小技术组合

| 组件 | 用途与边界 |
| --- | --- |
| Tokio + Axum | 一个进程提供 HTTP 与轻量 WS 通知，不另外建设实时网关 |
| SQLx + PostgreSQL | 普通 SQL、连接池、事务和聊天库迁移；不增加 ORM |
| serde / serde_json、tracing | JSON 契约、错误与结构化日志 |
| jsonwebtoken | 验证 Java 已签发的 RS256 JWT；只配置公钥 |
| reqwest | Rust 调用受服务凭据保护的 Core 内部 HTTP 接口 |
| redis 客户端 | 沿用已有 Access Token 黑名单、短期一次性聊天 WS ticket；不缓存整份聊天历史 |

SQLx 提供异步连接池及 PostgreSQL 通知监听；迁移由 Chat 自己维护，不让 Core Flyway 管理 Chat 私有表。[连接池](https://docs.rs/sqlx/latest/sqlx/pool/index.html)、[迁移](https://docs.rs/sqlx/latest/sqlx/macro.migrate.html)

依赖版本在真正建工程时确认兼容并固定到 `Cargo.lock`，固定 Rust toolchain；不把 docs.rs 的 latest 当成已经编译验证的依赖组合。SQL 迁移统一 LF，避免 Windows/Linux 校验差异。

### Nacos 和 RocketMQ 并非不支持 Rust

Nacos 组织提供 [Rust SDK](https://github.com/nacos-group/nacos-sdk-rust)，Apache RocketMQ 客户端仓库也包含 Rust 与功能支持表。[RocketMQ 客户端](https://github.com/apache/rocketmq-clients)

初版建议两者都不作为 Chat 的直接依赖：用配置化 `CHAT_BASE_URL`、`CORE_BASE_URL` 或容器 DNS 寻址；Java/Rust 之间用 Outbox 驱动 HTTP 投递。不需要包一层 Java 才能成为微服务，已有 Java 的 Nacos/OpenFeign/MQ 链路继续保留。SDK 对项目当前服务端版本的实际兼容性尚未验证；后续需要多副本自动发现或多消费者再接入，不做手写 Nacos 心跳或自制 MQ SDK。

## 3. 推荐的数据流

### 普通消息：HTTP 处理业务，WS 只提示刷新

1. 浏览器向 Rust POST 文本和 `clientMessageId`，用户身份取自已校验 JWT，不接受请求体指定发送人。
2. Rust 完成权限检查后，在一个短 PG 事务内处理去重、分配会话内序号、保存消息，并执行只含内部标识的 `pg_notify`。
3. 事务提交后返回已保存的消息。不是先报成功再靠内存队列落库。
4. Rust 监听器收到通知，只向本机相关连接发 `SYNC_REQUIRED`。浏览器合并连续提示，再通过已鉴权的 HTTP 按游标拉取新消息。
5. 提示丢失不丢历史：重连、重新聚焦和活跃界面的低频校对都会补拉。后台页暂停低频刷新，恢复时补拉。

WS 初版不传聊天正文、邀请内容或成员名单，不实现一套 WS 发送命令/业务 ACK/自动重发协议。私聊新消息按双方用户 ID 提示；群聊先通知已授权订阅当前空间的连接，其他空间的未读在会话列表刷新时更新。提示本身不包含群聊 ID、序号或敏感内容；不是承诺所有后台群聊逐条弹窗。

HTTP + WS 会比直接推正文多一次请求；这是减少协议、权限推送及重试状态机的选择，不是最低网络开销方案。客户端须合并提示并限制并发拉取，不每条通知立即并发发起请求。SSE 也能满足单向通知，但项目已有 WS 经验，初版不再引入第二种长连接方式。

### 为什么可以用 PostgreSQL 通知

`NOTIFY` 随事务提交后才发送，多个 Chat 实例可各自 `LISTEN`，不需要 Redis 路由表或每个实例一套聊天数据库。正文仍只存在 Chat 的共享 PG 中。[PostgreSQL NOTIFY](https://www.postgresql.org/docs/18/sql-notify.html)

它不是持久消息队列或 CDC：断线期间通知会丢失，SQLx 自动重连不会补回这些通知。先建立并提交监听，再校对状态；监听重连后触发本机连接补拉，低频校对兜底。[PostgreSQL LISTEN](https://www.postgresql.org/docs/18/sql-listen.html)、[SQLx PgListener](https://docs.rs/sqlx/latest/sqlx/postgres/struct.PgListener.html)

每个进程仅保留一条专用监听连接，不为每个用户开 PG 连接；监听连接不执行长事务。NOTIFY 队列及通知事务也有成本，队列异常可能使写事务失败，此时不得返回保存成功。本方案面向项目初版聊天，不用于替换 Yjs 高频正文流；将来若通知成为瓶颈再替换提示传输。

### 邀请与系统通知：保留 Outbox，暂不增加 Rust MQ 消费器

Core 同事务保存邀请与待投递事件，后台短事务批量领取事件，事务外请求 Rust 的内部事件接口。Rust 在一个事务中记录接收去重和邀请卡片，提交后才返回成功，Core 再确认投递完成。响应丢失时按同一 `eventId` 重试；重复事件不得重复生成卡片。

新增专用聊天投递记录，不将现有 PermissionOutbox 的一次 `published` 同时当成“MQ 与 Chat 都成功”。现有权限/删除 MQ 的 Topic、确认语义和消费路径不动。HTTP 只是投递通道，可靠性来自持久任务、租约、重试、接收端幂等和补偿。

collaboration 恢复通知使用现有 `notification_pending` 事实，按 `recoveryId` 幂等投递；Chat 确认入库后才标记完成。通过 Core 确认文档所属空间后，初版写入对应群聊的系统消息，仅当前有效空间成员可读；不根据文档 ID 向所有用户广播，也不额外创建“系统机器人账号”。空间/文档不可用时保留可解释的处理结果，不伪造已通知。

投递设置超时、并发上限和退避；永久无效事件停为可查询的失败状态，保留错误和人工重试入口，不无限高频重试、不静默删除。

## 4. 权限不复制：空间就是群聊的成员边界

一个 workspace 唯一对应一个群聊。Chat 不再保存权威的群成员副本：用户是否在空间内、空间是否归档，由 Core 决定。加入空间后就可访问群聊，离开后不可访问，不依赖“成员同步事件刚好到达”。已有空间采用授权后的幂等创建群聊入口，不要求全量迁移。

初版群聊发送、历史读取和订阅前，Rust 调用 Core 新增的聊天授权接口。为避免复制权限缓存及事件协议，该接口以当前数据库成员/空间状态做安全判定；普通展示信息仍可复用现有缓存。一次用户发言或一次历史分页有一次内部校验，不是逐字符调用。Core 超时则拒绝该受保护操作并让用户可重试，不把无法校验当允许。

这是资源与实现复杂度的取舍：群聊依赖 Core 可用性且增加一次 RPC/查询；不宣称最大吞吐。已通过授权、正在处理的请求仍有跨服务在途窗口，不承诺分布式原子撤权。若以后测出此调用是瓶颈，再评估带版本权限缓存，不先加一套群权限投影。

私聊权限由会话中的两个参与者决定；创建私聊时通过 Core 检查用户存在和可用，用户状态复核边界与聊天授权契约一并固定。只有内部事件入口可以生成邀请卡片/系统通知，普通发消息接口只能发文本。默认空间 ACTIVE 成员均可聊天，包括文档 VIEWER；这是待确认的产品规则，不扩张其文档编辑权限。

接受邀请继续调用 `POST /api/v1/invitations/{invitationId}/accept`，Chat 不授予空间权限。卡片上的历史展示状态不能充当授权依据；详情和点击结果以 Core 为准，不新建独立邀请列表页。

## 5. 最小数据模型

Chat 使用已有 PG 物理实例中的独立数据库与账号；不读取 Core 私有表，也不为每个 Chat 副本创建不同事实库。

| 表 | 最少职责 |
| --- | --- |
| `chat_conversation` | UUID、DIRECT/WORKSPACE 类型、私聊双方或 workspaceId、`last_seq`；双方规范化唯一、workspaceId 唯一 |
| `chat_message` | 会话、`seq`、发送人、TEXT/INVITATION/SYSTEM 类型、受限内容、客户端幂等 ID、时间；SYSTEM 可无用户发送人，但必须来自可信内部事件 |
| `chat_read_state` | 用户在会话中的已读位置；不是成员权限表，也不是网络接收确认 |
| `chat_event_inbox` | 来源 + eventId 唯一、载荷摘要及处理结果；与消息写入同事务，处理重复内部事件 |

无需存整份用户信息、密码或 JWT；昵称通过 Core 批量查询，禁止逐消息 N+1。必要请求结构保留，其余查询和响应尽量复用同一个数据结构，不制造多层快照/转换对象。

重要约束：

- `UNIQUE(conversation_id, seq)`；在会话行锁保护的同一短事务内递增 `last_seq` 并插入消息。会话内小范围串行即可，不加 Redis 分布式锁。
- `UNIQUE(conversation_id, sender_id, client_message_id)`；重试返回原结果，同一个幂等 ID 不同内容返回冲突。不能只依据时间戳或全局自增 ID 做实时补拉游标：分配顺序不等于事务提交顺序。
- 已读位置只单调前进且不能超过可见的消息水位；前端拉取游标与已读游标分开，防止刷新、离线补拉自动变成已读。
- 消息内容先只做文本和固定卡片 schema，禁任意 HTML。新 Chat 接口的 Long/seq 使用十进制字符串，UUID 用字符串；不改旧 Core 的 ID 契约。
- 群历史初版只允许当前有效空间成员访问；拟允许查看入群前历史。若需要只看入群后消息，必须在实施前改变这项规则和查询条件。

## 6. 认证与部署约束

实际 Core `JwtService` 当前签发 `iss/sub/iat/exp/jti`，`IdentityConfig` 还验证 Redis 黑名单；与早期 ADR 中的 JWKS、aud/sid 等设想并不完全一致。Rust 应对齐当前真实令牌，不假设这些额外字段已经存在。[jsonwebtoken 验证配置](https://docs.rs/jsonwebtoken/latest/jsonwebtoken/struct.Validation.html)

- HTTP 本地验 RS256、公钥、issuer、过期及必需身份字段；不接受算法由输入任意决定。只给 Chat 公钥，不给签发私钥。
- 兼容现有 `ccw:auth:access-token:blacklist:{jti}` 只读契约与剩余 TTL。key 统一封装在 Rust `keys.rs`，只授权必要 Redis 命令/前缀，Redis 故障不可绕过撤销检查。
- WS 通过已认证 HTTP 申请短期、单次聊天 ticket；独立 `chat` 用途、绑定 userId/jti/token 到期、限制 Origin、在 Redis 原子消费。不能复用文档 ticket 或把长效 JWT 放进 URL/日志。
- WS 到 token 到期关闭，定期复核撤销；即使通知连接尚未关闭，HTTP 仍独立鉴权，不能通过 WS 获取正文。浏览器注销后主动断开。
- Core↔Chat 内部接口使用独立服务凭据、限制来源和请求大小；用户 ID 只由可信服务传递。开发回环、生产 TLS，不公开内部事件写入端口。
- 私聊仅有两个参与者；群聊权限不信任前端上报成员列表。对账号限流、连接数、历史分页和消息长度设上限。

## 7. Rust 工程保持一个 crate

位置为 `backend/services/chat-service/`，包含 `Cargo.toml`、`Cargo.lock`、`rust-toolchain.toml`、`src/`、`migrations/` 和集成测试。不加入 Maven modules，不复制 Java 接口+Impl 到每个 Rust 函数；按 HTTP handler、业务函数、数据库访问分清职责，只有存在实际替换边界时才引入 trait。

初始资源建议值仅用于限制，不是实测收益：PG 池最多 5 条业务连接加 1 条监听连接；HTTP 文本最多 4 KiB、分页默认 50/上限 100；WS 提示合并且队列有界，慢连接超时断开后补拉。显式配置较小的 WS 缓冲/消息上限，不存用户全部历史于内存；不得在持锁或事务中等待 Core HTTP。

Tokio 的有界 channel 可以施加背压，但业务需要明确满队列与关闭处理，不用无界队列代替设计。[Tokio channels](https://tokio.rs/tokio/tutorial/channels)

Java 保持现有 Windows IDEA 工作方式；Rust 最终提供 Linux release 二进制/多阶段 Docker 镜像。具体本机开发方式在建工程时选择，不替换用户 Java 环境。资源有限时编译限制 Cargo 并行 jobs；构建开销与服务常驻内存分开记录，不用 debug 构建作性能结论。

## 8. 按闭环推进的实施顺序

| 步骤 | 实施内容 | 完成标志 |
| --- | --- | --- |
| 1. 最小 Rust 服务 | 固定工具链、配置、健康检查、独立库迁移、真实 JWT/黑名单、私聊文本写入/历史读取 | 两个已注册用户可发消息；重试不重复；第三人不能读取 |
| 2. 邀请和空间群聊 | Core 聊天授权、Outbox→HTTP→inbox、邀请卡片、workspace 唯一群聊、已读位置 | 收到邀请并通过 Core 接受后可访问群聊；离开后拒绝读取/发送 |
| 3. 实时提示与补拉 | 一次性票据、WS、PG 监听、限流/背压、重连校对 | 单节点重启不丢历史；少量双节点功能验证能收到提示，漏提示后能补齐 |
| 4. 最小页面和系统通知 | 私聊/当前空间群聊、邀请按钮、错误/发送中状态、恢复通知可靠投递 | 不靠手调接口完成两用户加入空间并协作聊天的演示 |

第一步只做基础私聊，不一下子把所有依赖、群聊同步和通知都写完。接口草案：

- `POST /api/v1/chat/direct-conversations`：指定对方，创建或返回唯一私聊。
- `POST /api/v1/chat/conversations/{id}/messages`：`clientMessageId` + `text`，成功返回已保存消息。
- `GET /api/v1/chat/conversations/{id}/messages?afterSeq=...&limit=...`：按会话序号增量查询；首次/向前翻页另明确 beforeSeq 模式，不混用游标。
- 后续再加会话列表、空间群聊入口、已读位置、WS ticket、Core 授权与 Rust 内部事件接口。公共响应沿用 `{code,message,data}`，状态码与业务错误在实施前列清。

上述接口是草案，不代表已可调用。入门只需围绕当前实现解释 `struct/enum`、`Result`、`async/await`、共享状态与有界 channel，不要求用户先完整学习 Rust 再推进。

## 9. 验收与范围控制

实施阶段验证：事务失败不发成功、响应丢失安全重试、重复/乱序通知不产生重复消息、越权/撤权、过期或注销令牌、Chat 停机后 Outbox 重投、掉提示后补拉、已有空间可进入群聊、慢连接不会扩大队列、PG/Redis/Core 故障返回可解释错误。消息仍在输入框或发送失败列表，不把失败伪装成已送达。

本阶段先做有界功能测试，不自动开展本地压测或云端大矩阵。若之后需要证明 Rust 的资源收益，另行授权固定环境的空载/少量空闲连接/固定消息率检查，记录 release RSS、CPU、连接缓冲、DB 连接数及端到端延迟；没有同功能 Java 对照就不发布“比 Java 节省多少”的结论。

功能完成后再考虑附件与编辑器交互。Nacos SDK、Rust MQ 消费器、权限投影、复杂消息搜索均不作为此阶段前置任务。
