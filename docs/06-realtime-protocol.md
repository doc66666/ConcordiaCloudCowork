# ConcordiaCloudCowork 实时协作协议 v0.1

> 文档状态：实现前协议基线  
> 线协议版本：`0.1`  
> 服务端：Java 21 + Netty；R0.3 后由 realtime-gateway 转发至 Java `collaboration-service` 实例（collaboration node）  
> 客户端：React/Tiptap/Yjs custom provider  
> CRDT codec：TypeScript/Yjs 异步服务，不进入实时写入热路径

## 当前可运行实现覆盖说明（2026-10-18）

JOIN 新增可选 `recoveryAware:true`；恢复过的文档拒绝不支持草稿隔离的旧客户端（4406）。`RECOVERY_IN_PROGRESS` 为可重试 ERROR/4503，前端自动重连只尝试 3 次，之后保留本地草稿及手动入口。仍有编辑权限且曾完成同步时，断线不禁用本地编辑；本地修改不代表云端已保存。部署需协调更新全部协作节点和前端，恢复边界见 README。

下文保留早期设计基线，其中 owner/gRPC、独立 ACK 等不是当前已实现能力。Presence 已以本节列出的轻量协议落地，不能直接按下方早期示例调用。当前权威运行说明见 [collaboration-service README](../backend/services/collaboration-service/README.md)。本阶段使用 Redis Streams 分发，ownerEpoch 固定 0；TS 进入更新格式校验路径，快照合并在后台执行。数据库写入始终在后台批量归档路径。

当前正文控制消息沿用 `v/type/requestId/data` 信封，ID/序号是十进制字符串：

| 消息 | data 关键字段 | 含义 |
|---|---|---|
| JOIN_ACCEPTED | documentId, accessMode, permissionVersion, contentSyncReady | 鉴权成功，首次仍未完成正文同步 |
| SNAPSHOT_BEGIN | serverSeq, bytes, recoveryId | PG 已提交的完整 Yjs 快照；recoveryId 初始为 "0"，有损回退后为 UUID |
| SNAPSHOT_CHUNK | offset, payload | 连续偏移的 Base64 分片，每片原始数据最多 12 KiB |
| SNAPSHOT_END | serverSeq | 同恢复标识下应用快照及本地待发更新；标识变化先备份隔离旧草稿，不重放旧增量 |
| APPLIED（客户端） | serverSeq | 已连续应用到的位置，不能超过服务端已发送位置 |
| SYNC_READY | serverSeq | 已追上 JOIN 时捕获的日志水位，可以提交更新 |
| UPDATE_RECEIVED | clientSeq, serverSeq, status | APPENDED/DUPLICATE；仅收到，不是最终保存确认 |
| PROGRESS | head, archivedSeq | 定期头部与 PG 耐久水位；客户端清理被 archivedSeq 覆盖的已映射待发送记录 |
| HELLO | connectionId, features, heartbeatIntervalMs, heartbeatTimeoutMs | 连接 ID 由服务端产生；document-presence 标志表示可发送在线位置 |
| PING / PONG | {} | JOIN 后自动心跳；默认 10 秒发送，服务端 30 秒无合法入站消息则关闭 4408 |
| PRESENCE_UPDATE（客户端） | anchor, head | 两个 Yjs 相对位置的 Base64，失焦 null/null；不带 userId/documentId；只在 SYNC_READY 后允许，VIEWER 也可发送 |
| PRESENCE_SNAPSHOT | documentId, participants, available, capacityReached, limit, leaseMs | 集群最新在线状态，非业务历史；失败时 available=false，不代表无人在线 |

每个 participant 为 `{connectionId,userId,clientInstanceId,generation,anchor,head}`；身份和 generation 由服务端绑定，位置为客户端数据。每文档最多 32 个连接，按 connectionId 区分同用户多个标签页；颜色由前端按 userId 稳定计算，暂不携带昵称/头像。单段位置最长 256 个 Base64 字符，客户端无权填写其他字段。服务端验证编码和长度，不解析 CRDT 位置语义；前端解析失败只隐藏该光标，不能中断正文。

Presence 是可覆盖的最新状态：前端 100ms 合并、服务端最多 10Hz 接纳，worker 默认 500ms 按文档同步。Redis TIME 租约默认 15 秒，节点丢失时过期清除；正常断线主动删除。未知依赖对应的位置暂不显示，正文到达后重新解析。整个 Redis 不可用时正文也会受影响；Presence 单独失败不关闭正文。恢复/删除 generation 变化不允许旧状态污染新代次。以下早期 Presence/心跳示例保留为设计记录，以本节为当前实际契约。

二进制 CLIENT_UPDATE/SERVER_UPDATE 使用本文的 64 字节头；flags=0、ownerEpoch=0。来源连接也接收自己的 SERVER_UPDATE，保持序号连续。客户端应用远端更新时标记 origin，避免再次发送。重复编号忽略，出现缺口或恢复代次变化时关闭连接并重新 JOIN，不能直接跳到最新编号。

新连接暂不使用 lastSeenServerSeq 跳过完整快照。IndexedDB 保存未归档的原始 Yjs 更新，收到 UPDATE_RECEIVED 不删除；断线时清除内存中的 serverSeq 映射，重连后以返回的新映射等待 PG 水位。Yjs 幂等性允许原始更新安全重放。

实现依据：[Yjs update/mergeUpdates 语义](https://docs.yjs.dev/api/document-updates)、[Redis AOF 持久化策略](https://redis.io/docs/latest/management/persistence/)。合并 CRDT 状态不等于导出普通文本文件。

本文定义 Browser 与 Java 实时服务之间的外部 WebSocket 协议。gateway 与 collaboration node 之间的 gRPC 协议在 R0.3 单独定义，不把内部路由细节泄露成浏览器契约。

---

## 1. 目标、非目标与不变量

### 1.1 v0.1 要解决什么

- WebSocket 建连、短期 ticket 握手鉴权和文档 JOIN。
- 浏览器发送 Yjs binary update；Java 将它视为 opaque bytes。
- update 持久化提交后 ACK，ACK 丢失时安全重发。
- 首次加入、断线重连、snapshot + operation catch-up。
- Presence/光标的临时广播。
- 慢客户端、超大帧、权限撤销和服务故障的确定行为。
- 为 R0.3 的 owner epoch、fencing 和故障转移预留字段。

### 1.2 v0.1 不做什么

- Java 不解析或实现 Yjs CRDT，不接收手写的 `INSERT(position,text)` 操作。
- 不保证网络 exactly-once；网络采用 at-least-once，数据库唯一键提供 exactly-once storage effect。
- 不把 RocketMQ 放进编辑热路径。
- 不对 presence 做耐久化，不保证每个光标包都到达。
- 不支持 block/subdocument 分片；一篇文档对应一个 Y.Doc。
- v0.1 一条 WebSocket 连接只 JOIN 一篇文档。多文档复用若有真实需求，在后续版本协商。
- 暂不统一为 Protobuf；控制帧优先保持可读、可调试。

### 1.3 协议不变量

1. **Durable ACK**：只有 operation 与 stream head 在 PostgreSQL 同一事务提交后，才能发送 `ACK`。
2. **幂等身份**：`(documentId, clientInstanceId, clientSeq)` 唯一标识一个客户端 update。
3. **有 ACK 则可恢复**：任何已 ACK update 在 owner 重启后必须能由 snapshot + operation log 恢复。
4. **无静默丢帧**：文档 update 不能因背压被悄悄丢弃；无法继续时必须 `RESYNC_REQUIRED` 或断开。
5. **租户身份不由客户端声明**：`userId/workspaceId/permission` 来自 ticket 和服务端查询；客户端字段只作定位请求。
6. **owner epoch 只作 fencing**：Yjs 收敛不依赖全局操作顺序；`serverSeq/epoch` 用于日志、去重、回放和故障恢复。
7. **codec 隔离**：TypeScript codec 故障只能延迟 snapshot/materialize/search，不能阻塞实时 ACK。

---

## 2. 参与者与术语

| 名称 | 含义 |
|---|---|
| Browser | Tiptap + Yjs + custom provider；负责生成/应用 Yjs update |
| Realtime Server | R0.1～R0.2 为单个 Java `collaboration-service`；R0.3 后为 Java Netty gateway |
| Document Owner | 串行处理某文档事件、分配 `serverSeq`、持久化和 fan-out 的 Java collaboration node |
| Codec Service | TypeScript/Yjs 无状态异步服务，执行 merge/GC/materialize/validate |
| `serverSeq` | ConcordiaCloudCowork 给已提交 update 分配的文档内连续序号 |
| `ownerEpoch` | owner lease 每次重新获取时递增的 fencing token |
| durable watermark | 当前已提交最大 `serverSeq` |
| `lastSeenServerSeq` | 客户端已连续应用的最大服务端序号，不是“见过的最大值” |
| pending outbox | 浏览器 IndexedDB 中尚未收到 ACK 的原始 update envelope |

---

## 3. 身份模型

协议必须区分以下五个身份：

| 字段 | 生成者/生命周期 | 用途 | 是否可信 |
|---|---|---|---|
| `userId` | identity-service；账号生命周期 | 授权、审计 | 只信 ticket 解析结果 |
| `deviceId` | 浏览器首次使用生成 UUID，持久保存在本地 | 区分同一用户设备、审计 | 与已认证用户绑定后使用，不单独授权 |
| `clientInstanceId` | 每次编辑器 provider 生命周期生成 UUID | update 去重、presence clock 域 | 作为幂等标识，不作为授权身份 |
| `clientSeq` | 同一 client instance 从 1 单调递增 | update 去重 | 必须随 pending envelope 持久化 |
| `connectionId` | Java server 在 socket 建立时生成 UUID | 日志、连接级状态 | 服务端生成 |

注意：

- 同一用户可同时打开多个标签页，因此不能使用 `(userId,clientSeq)` 去重。
- `clientSeq` 不能因重连归零；同一次 provider 重连继续递增。
- pending outbox 中必须保存原 `clientInstanceId/clientSeq/updateBytes`。若页面崩溃后由新 provider 恢复旧 pending，仍以原 envelope 重发；不能换新身份，否则数据库无法识别重复。
- 浏览器传来的 `userId`、角色、workspaceId 即使存在也全部忽略；服务端从 ticket 与 document metadata 解析。

---

## 4. 传输、安全与连接建立

### 4.1 Endpoint 与子协议

```text
GET /realtime?ticket=<single-use-ticket>
Sec-WebSocket-Protocol: concordia-cloud-cowork.realtime.v0.1
Origin: https://allowed-ui.example
```

- 非本地环境必须使用 `wss://`。
- 服务端必须校验 `Origin` allowlist、子协议和 HTTP Upgrade headers。
- 若不支持请求的子协议，不升级连接或升级后立即以 close code `4406` 关闭。
- 不在 URL 中放长期 access JWT、refresh token 或 document permission。v0.1 的 URL 只携带 30 秒、单次使用的 opaque ticket；gateway、反向代理和 APM 必须关闭或脱敏 query logging。

### 4.2 WS ticket

**2026-10-20 正式路由决策（新代码未执行验证）：** 请求可增加 `failedEndpoints`，最多 3 个不含 ticket 的失败入口地址。Core 仍先鉴权，再按 `soft-affinity`（默认）/`spread`/`fixed` 选择地址签发新票据。软亲和不绑定文档唯一所有者，不迁移健康连接；不同节点上的同文档连接继续依赖共享日志同步。配置、升级限制与待验收事项见 [collaboration-service README](../backend/services/collaboration-service/README.md)。下方 2026-10-05 段落保留为早期阶段记录，不代表当前全部功能状态；当前确认、水位和故障语义以 [总体架构](03-architecture.md) 为准。

**实现状态（2026-10-05）：已接通 core 签发 → collaboration 原子消费票据并鉴权 → HELLO → JOIN 向 core 复核当前权限 → 单 JVM 文档会话 → PING/PONG、LEAVE/断线清理。仅实现接入子集；持续撤权、子协议协商、正文/Yjs、操作序号/快照/同步仍未实现。以下完整同步契约仍为目标，不能把 JOIN_ACCEPTED 当成已进入正文 LIVE。当前实际字段见 §5.3 阶段说明。**

浏览器先使用 HTTPS access token 请求一次性 ticket：

```http
POST /api/v1/documents/10086/ws-tickets
Authorization: Bearer <short-lived-access-token>
Content-Type: application/json

{
  "deviceId": "4ca1f0c4-32b7-4c32-9e9f-9b50745db873",
  "clientInstanceId": "36fa3dc2-dc84-4cab-a9a2-0cf3440c167f"
}
```

签发成功返回 HTTP 201，`Cache-Control: no-store`，沿用现有 `ApiResponse`，不额外包装：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "webSocketUrl": "ws://127.0.0.1:8082/realtime?ticket=<随机值>",
    "expiresInSeconds": 30,
    "expiresAt": "2026-10-04T08:00:30Z"
  }
}
```

当前签发逻辑：

- JWT 提供 userId；前端只提供两个 UUID。deviceId 标识浏览器端，clientInstanceId 标识本次编辑器实例，都不是认证凭据。
- 通过 core 的 ReferenceDataService 查询用户、空间、成员与节点：先 Redis，未命中再查 PostgreSQL 并回填；不另外缓存一份 ticket 权限结果。验证 ACTIVE 与 OWNER/ADMIN/EDITOR/VIEWER；不可见/不存在统一 404，文件夹返回 400。默认基础数据缓存 TTL 30 秒，业务写入提交后更新已有缓存；缓存一致性边界见 [数据模型 §14](04-data-model.md#14-查询缓存已实现2026-10-05)。
- `SecureRandom` 生成 32 字节，Base64URL 编码为 43 字符 ticket。Redis key 为 `ccw:ws:ticket:<SHA-256(ticket)的小写十六进制>`，不会直接存原始 ticket。
- Redis value 是 JSON：`schemaVersion=1`、`userId`、`workspaceId`、`documentId`、`nodeType=DOCUMENT`、`role`、`permissionVersion`、`deviceId`、`clientInstanceId`、`issuedAt`、`expiresAt`。时间使用 UTC ISO-8601；ID/版本为整数；UUID 转小写。
- `permissionVersion` 是 **workspace.permission_version**，不是文件 rowVersion 或成员自己的版本。role/version 仅是签发时快照，不能代替 JOIN 时权限复核。
- 一条 Redis SET NX + TTL 完成存储；默认 30 秒，配置仅允许 1～60 秒。Redis 失败返回 503，不降级匿名放行。不新增数据库表。
- `REALTIME_PUBLIC_URL` 配置返回的连接地址；本机可用 ws，非本机要求 wss，地址不含 query/fragment。`WS_TICKET_TTL_SECONDS` 配置票据期限，与登录 JWT 的 24 小时有效期无关。
- 每次请求都生成新票据，不做幂等重放。签发限流待补，正式部署前必须完成；含 ticket 的 URL 不能写日志或浏览器持久存储。

当前消费端行为：

- `WsTicketHandshakeHandler` 位于 HTTP 聚合之后、WebSocket 升级之前；校验 GET/Upgrade/路径/Origin 与单个 ticket 参数。
- 独立有界 authWorkers 负责同步 Redis 查询，避免阻塞 I/O 线程；GETDEL 原子取出并删除。随后校验 schemaVersion、文档类型、身份字段、角色、UUID、issuedAt/expiresAt。未知 schema、损坏数据与过期票据均拒绝且不回填。
- 成功后将同一个 DTO 放入 Channel Attribute，并清除请求 URI 的敏感 query，再交给 Netty 升级。票据不是 JWT，不重新信任前端自报 userId/role。
- 无效票据 401，非法/缺失 Origin 403，错误路径 404，Redis 故障 503。每次重连重新申请票据；网络失败可能已消费票据，不重试旧值。
- 前端显式点击“建立实时连接”申请票据并 new WebSocket；关闭弹窗/切换空间/退出登录时销毁连接，晚到的申请结果不会重新连接。只保存非秘密的 deviceId，不持久化票据。
- 单次消费保证针对正常工作的 Redis 实例；复制/故障转移场景不宣称端到端 exactly-once。尚无持续连接撤权机制，JOIN 只复核加入时权限；当前不接收正文更新，不能把接入认证当永久正文写权限。

正式协议仍须遵循的语义：

- 高熵随机值，默认 30 秒过期、只能消费一次，并绑定 `userId/documentId/deviceId/clientInstanceId/permissionVersion`。
- Redis 原子取出并删除，消费后校验服务端绑定信息；校验失败同样不恢复票据。
- gateway 在返回 HTTP `101 Switching Protocols` 前消费 ticket；无效/过期 ticket 直接以 HTTP `401/403` 拒绝升级。
- ticket 不包含长期权限承诺；JOIN 时仍查询/校验当前文档权限，并要求 JOIN 的 document/client instance 与 ticket 绑定一致。
- ticket、JWT、update bytes 不写日志。

ticket endpoint 返回完整的短期 `webSocketUrl`。浏览器不要把 URL 或 ticket 持久化；若 upgrade 失败，重新申请 ticket，不能重复使用同一值。

### 4.3 心跳

- server 空闲 20 秒发送应用层 `PING`；browser 立即回 `PONG`。
- 45 秒没有收到任何有效入站帧，server 以 `4408 HEARTBEAT_TIMEOUT` 关闭。
- 时间为初始配置值，不是协议永久常量；`HELLO.heartbeatIntervalMs` 和 `idleTimeoutMs` 为准。
- 心跳只证明连接可达，不续租 owner，也不代替权限复核。

---

## 5. JSON 控制帧

### 5.1 通用 envelope

所有 text WebSocket message 必须是一个 UTF-8 JSON object：

```json
{
  "v": "0.1",
  "type": "JOIN",
  "requestId": "01992a58-8c51-7bd1-887c-98e15c9d1a26",
  "sentAt": "2026-09-16T08:00:00.123Z",
  "data": {}
}
```

| 字段 | 必需 | 规则 |
|---|---|---|
| `v` | 是 | 固定为协商成功的 `0.1` |
| `type` | 是 | 大写 snake case；未知 type 返回 `UNSUPPORTED_MESSAGE_TYPE` |
| `requestId` | 请求帧是 | UUID；响应原样回传，事件帧可为 `null` |
| `sentAt` | 否 | 仅用于诊断，不能用于 lease、排序或安全判断 |
| `data` | 是 | object；每种 type 独立 schema |

限制：控制帧初始最大 32 KiB；超过即返回 `CONTROL_FRAME_TOO_LARGE` 并关闭。JSON 解析必须设嵌套深度、字符串长度和字段数量限制。

### 5.2 HELLO（握手已完成鉴权）

server 升级连接后首先发送：

```json
{
  "v": "0.1",
  "type": "HELLO",
  "requestId": null,
  "data": {
    "connectionId": "c0ce43e3-4356-4a51-80d5-f8af14731909",
    "userId": "10001",
    "ticketDocumentId": "10086",
    "serverTime": "2026-09-16T08:00:00.000Z",
    "heartbeatIntervalMs": 20000,
    "idleTimeoutMs": 45000,
    "maxControlFrameBytes": 32768,
    "maxUpdateBytes": 1048576,
    "features": ["durable-ack", "delta-catchup", "snapshot-catchup", "presence-v1"]
  }
}
```

能够收到 `HELLO` 表示一次性 ticket 已被 gateway 原子消费，但不代表当前仍有文档权限；browser 必须在 5 秒内发送与 ticket 绑定信息一致的 `JOIN`，owner 会重新验权。v0.1 不再发送 JSON `AUTH`，避免同时维护“upgrade 鉴权”和“连接内鉴权”两套模式。

### 5.3 JOIN

当前内部权限接口使用与 ticket 签发相同的基础实体缓存，**不是每次 JOIN 都查数据库，也不是持续每帧请求 core**。首次 JOIN 仍有一次 collaboration→core HTTP 调用；命中缓存时 core 无须查表。已有 Channel 权限仍只在 JOIN 保存，没有本次变更通知/CDC；缓存 TTL 不会自动刷新 Channel 内的 joinedAccess。本轮未修改连接状态机或集群分发。

**当前接入子集（2026-10-05）：** 校验 JOIN 绑定、lastSeenServerSeq 非负 long 和 schemaVersion=1；有界 worker 调用 core 内部 `GET /internal/v1/documents/{documentId}/access?userId=...&workspaceId=...`，使用独立服务凭据。成功后回到 EventLoop 注册连接，返回 `JOIN_ACCEPTED {documentId,accessMode,permissionVersion,contentSyncReady:false}`；没有 ownerEpoch/durableHighWatermark/syncPlan，不启动内容同步。HELLO 只公告 document-session feature、5 秒 JOIN 截止时间和 32 KiB 控制帧限制，不公告未实现的心跳/正文能力。同文档重复 JOIN 幂等回复；LEAVE `{documentId}` 返回 LEAVE_OK 后以 1000 关闭，断线移除最后一个参与者时清理空会话。第三次格式错误关闭 4400。新增 JOIN_IN_PROGRESS（保持连接）、JOIN_TIMEOUT（关闭 4408）、AUTHORIZATION_UNAVAILABLE（可重试、关闭 4503）。详见 [实时服务 README](../backend/services/collaboration-service/README.md)。下文 high watermark/catch-up 是后续目标。

```json
{
  "v": "0.1",
  "type": "JOIN",
  "requestId": "68531a15-b1c0-4743-a116-9d8101369ff6",
  "data": {
    "documentId": "10086",
    "clientInstanceId": "36fa3dc2-dc84-4cab-a9a2-0cf3440c167f",
    "lastSeenServerSeq": "4217",
    "schemaVersion": 1
  }
}
```

规则：

- `documentId/serverSeq/epoch` 作为十进制字符串传输，服务端解析为正数 Java `long`。
- `lastSeenServerSeq=0` 表示没有服务端水位；它不表示本地 Y.Doc 为空。
- JOIN 在 owner 的该文档事件队列中串行建立 high watermark，避免 catch-up 与 live 之间出现窗口。
- server 在此时重新校验 Workspace membership、document override 和 `permissionVersion`。
- v0.1 已 JOIN 后再次 JOIN 其他 document 返回 `ONE_DOCUMENT_PER_CONNECTION`。

初始响应：

```json
{
  "v": "0.1",
  "type": "JOIN_ACCEPTED",
  "requestId": "68531a15-b1c0-4743-a116-9d8101369ff6",
  "data": {
    "documentId": "10086",
    "accessMode": "EDIT",
    "permissionVersion": "19",
    "ownerEpoch": "7",
    "durableHighWatermark": "4250",
    "syncPlan": "DELTA"
  }
}
```

`accessMode` 为 `VIEW/COMMENT/EDIT/MANAGE` 之一。客户端 UI 的只读状态不是安全边界；server 必须拒绝 Viewer 的 update。

### 5.4 Catch-up 控制帧

server 选两种计划之一：

- `DELTA`：`lastSeenServerSeq` 仍在保留窗口内，直接发送后续 operation。
- `SNAPSHOT_PLUS_DELTA`：客户端太旧或首次加入，先发送当前 VALID snapshot，再发送 snapshot 之后到 high watermark 的 operation。

开始：

```json
{
  "v": "0.1",
  "type": "SYNC_BEGIN",
  "requestId": null,
  "data": {
    "documentId": "10086",
    "plan": "SNAPSHOT_PLUS_DELTA",
    "snapshotServerSeq": "4000",
    "targetServerSeq": "4250"
  }
}
```

随后发送 binary `SNAPSHOT`（若需要）和按 `serverSeq` 升序的 `SERVER_UPDATE`。结束：

```json
{
  "v": "0.1",
  "type": "SYNC_END",
  "requestId": null,
  "data": {
    "documentId": "10086",
    "targetServerSeq": "4250"
  }
}
```

browser 应用成功后：

```json
{
  "v": "0.1",
  "type": "SYNCED",
  "requestId": "3bd4491f-88b9-4858-98bd-0f6ab772aa28",
  "data": {
    "documentId": "10086",
    "appliedThroughServerSeq": "4250"
  }
}
```

owner flush 在 catch-up 期间缓存的 `> targetServerSeq` 更新；全部有序交付后发送：

```json
{
  "v": "0.1",
  "type": "JOIN_READY",
  "requestId": null,
  "data": {
    "documentId": "10086",
    "liveFromServerSeq": "4251",
    "ownerEpoch": "7"
  }
}
```

只有进入 `LIVE` 后，browser 才开始发送 pending outbox。pending update 可能已经存在本地 Y.Doc 中；再次应用 server snapshot/update 安全依赖 Yjs 幂等性。

### 5.5 ACK

```json
{
  "v": "0.1",
  "type": "ACK",
  "requestId": null,
  "data": {
    "documentId": "10086",
    "clientInstanceId": "36fa3dc2-dc84-4cab-a9a2-0cf3440c167f",
    "clientSeq": "83",
    "serverSeq": "4251",
    "ownerEpoch": "7",
    "result": "COMMITTED",
    "durableAt": "2026-09-16T08:01:04.417Z"
  }
}
```

`result`：

- `COMMITTED`：本次请求完成首次持久化。
- `DUPLICATE`：相同幂等键此前已提交，返回原 `serverSeq`。

两者都允许浏览器删除对应 pending envelope。不能使用“已写入 owner 内存”“已排入线程池”“已发给 MQ”作为 ACK 条件。

### 5.6 LEAVE、PING、PONG 与 gap

- `LEAVE {documentId}`：优雅退出；server 清理 subscription/presence 后回 `LEAVE_OK`。
- `PING {nonce,serverTime}` / `PONG {nonce}`：应用层心跳。
- browser 若收到大于 `lastSeenServerSeq + 1` 的 live `SERVER_UPDATE`，不得直接推进水位；发送：

```json
{
  "v": "0.1",
  "type": "GAP_DETECTED",
  "requestId": "244c5375-a073-45e1-ad5b-10e05a2b4604",
  "data": {
    "documentId": "10086",
    "expectedServerSeq": "4258",
    "receivedServerSeq": "4260"
  }
}
```

server 转入 resync；不能让客户端自行猜测缺失 update 不重要。

---

## 6. Binary Yjs 数据帧

### 6.1 固定 64-byte header

所有多字节整数使用 network byte order（big-endian）。header 后紧跟 `payloadLength` 字节的原始 Yjs update。

| Offset | 大小 | 字段 | v0.1 规则 |
|---:|---:|---|---|
| 0 | 2 | `magic` | ASCII `CX`，即 `0x43 0x58` |
| 2 | 1 | `major` | `0` |
| 3 | 1 | `minor` | `1` |
| 4 | 1 | `kind` | 见 6.2 |
| 5 | 1 | `flags` | 见 6.3；未定义 bit 必须为 0 |
| 6 | 2 | `headerLength` | v0.1 固定 `64` |
| 8 | 8 | `documentId` | 正数 signed-long 范围 |
| 16 | 8 | `ownerEpoch` | client 使用 JOIN 得到的 epoch；0 仅用于尚无 owner 的测试 |
| 24 | 8 | `serverSeq` | client update 为 0；server update/snapshot 为实际水位 |
| 32 | 16 | `clientInstanceId` | UUID raw bytes；snapshot 全 0 |
| 48 | 8 | `clientSeq` | client/server update 的原始 seq；snapshot 为 0 |
| 56 | 4 | `payloadLength` | unsigned，必须等于剩余字节数 |
| 60 | 4 | `payloadCrc32c` | 对 payload 计算 CRC32C |
| 64 | N | `payload` | Yjs update bytes |

解析顺序必须是：检查 magic/version/headerLength → 检查帧总长和配置上限 → 读取元数据 → 校验 payload 长度与 CRC32C → 才复制/交给业务层。Netty EventLoop 上不得执行数据库、阻塞 RPC 或 Y.Doc materialize。

PostgreSQL 中另存 SHA-256 checksum；CRC32C 是线协议快速损坏检测，不代替耐久校验。

### 6.2 `kind`

| 值 | 名称 | 方向 | payload |
|---:|---|---|---|
| `0x01` | `CLIENT_UPDATE` | Browser → Java | `Y.encodeStateAsUpdate` 或 Yjs transaction 产生的 update |
| `0x02` | `SERVER_UPDATE` | Java → Browser | 原样持久化的 update；含已分配 `serverSeq` |
| `0x03` | `SNAPSHOT` | Java → Browser | 能构建完整 Y.Doc 的 Yjs state update；`serverSeq` 是 snapshot watermark |

server 不接收 browser 发送的 `SERVER_UPDATE/SNAPSHOT`。违反方向返回 `INVALID_BINARY_KIND`。

### 6.3 Flags

| Bit | 名称 | 含义 |
|---:|---|---|
| `0x01` | `CATCH_UP` | 此 `SERVER_UPDATE` 属于 JOIN/reconnect 回放 |
| `0x02` | `ORIGIN_SELF` | 接收者是该 update 的发起连接；仅提示，不能用于幂等 |
| `0xFC` | reserved | v0.1 必须为 0 |

Yjs apply 时 provider 必须使用一个不会再次触发 outbound send 的本地 origin marker，避免收到广播后形成发送回环。

### 6.4 初始大小限制

| 项目 | 初始值 | 超限行为 |
|---|---:|---|
| 单个 client update payload | 1 MiB | `UPDATE_TOO_LARGE`，不持久化 |
| 单个 WS snapshot payload | 16 MiB | `SNAPSHOT_TOO_LARGE`/重新设计分块或对象下载后再放宽 |
| 一次 catch-up operation 数 | 5,000 | 优先 snapshot plan |
| 一次 catch-up 总字节 | 32 MiB | `RESYNC_REQUIRED`，选择更新 snapshot |

这些值是安全起点，不是性能结论。只能依据压测与真实文档大小调整，并把服务端公告值放进 `HELLO`。Yjs update 已压缩，v0.1 对 binary update 禁用 per-message deflate，避免 CPU 和内存放大风险。

---

## 7. 一次 update 的完整生命周期

1. 用户编辑触发 Yjs local transaction。
2. provider 获取 Yjs update，分配 `clientSeq`，将完整 envelope 原子写入 IndexedDB pending outbox。
3. subscription 为 `LIVE` 后发送 `CLIENT_UPDATE`。
4. Java gateway 检查连接状态、JOIN、权限、帧大小、速率、CRC；R0.3 转发到当前 owner。
5. owner 以 document event loop 串行执行 epoch 与幂等检查。
6. owner 在同一 PostgreSQL 事务中验证 fencing、分配 `serverSeq`、插入 operation、推进 stream head。
7. commit 成功后，owner 发送 ACK，并向订阅该文档的每个 gateway 发送一份 `SERVER_UPDATE`；gateway 再本地 fan-out。
8. 发起浏览器收到 ACK 后删除 pending；收到自己或他人的 `SERVER_UPDATE` 时按 Yjs 幂等 apply。

ACK 与广播在网络上的到达先后不构成语义：

- 先广播后 ACK：本地重复 apply 安全，pending 仍保留到 ACK。
- 先 ACK 后广播：pending 可删除，广播随后使其他连接收敛。
- commit 后进程崩溃且两者都未到：重连 catch-up 可读到 operation；发起者重发会拿到 `DUPLICATE` ACK。

---

## 8. 去重与重连

### 8.1 服务端去重

最终防线是数据库：

```text
UNIQUE(workspace_id, document_id, client_instance_id, client_seq)
```

owner 可维护短期内存 dedupe cache 降低数据库读取，但 cache miss 不能证明“未处理”。遇到唯一键冲突时查询原行，只有 checksum 与原记录一致才返回 `DUPLICATE` ACK；若同一幂等键携带不同 payload，返回不可重试的 `IDEMPOTENCY_KEY_REUSED` 并记录安全日志。

不要求 `clientSeq` 到达时连续。离线队列、重试和连接切换可能导致乱序；Yjs 本身允许 update 乱序，服务端只保证每个被接受的 envelope 产生一个稳定 `serverSeq`。

### 8.2 客户端重连算法

1. socket 断开后保留 Y.Doc、`lastSeenServerSeq` 和 pending outbox。
2. 使用 full-jitter exponential backoff：初始约 250 ms，上限 30 s；`RATE_LIMITED/SERVER_OVERLOADED` 尊重 `retryAfterMs`。
3. 获取新 WS ticket，用返回的短期 URL 建立已认证 socket。
4. 使用“已连续应用”的 `lastSeenServerSeq` JOIN。
5. 应用 snapshot/delta 并进入 LIVE。
6. 按原 `clientInstanceId/clientSeq` 重发所有 pending；可按 seq 排序，但正确性不依赖只发一次。
7. 收到各自 ACK 后逐条删除 pending。

不会因重连而丢弃 pending，也不能因为看见相同文本就自行认为 update 已保存。

### 8.3 `RESYNC_REQUIRED`

触发条件包括：

- 客户端水位早于 `min_retained_server_seq`，且没有可用快照计划。
- catch-up buffer 超过字节/条数限制。
- gateway 检测到内部 fan-out gap。
- 慢客户端 outbound hard limit。
- owner epoch 切换后无法证明无 gap。

server 发送错误后停止 live updates。browser 保留本地 pending，重新 JOIN 获取 snapshot/delta；不得清空本地未 ACK 编辑。

---

## 9. Presence 协议

Presence 是 JSON 临时事件，不影响 durable watermark：

```json
{
  "v": "0.1",
  "type": "PRESENCE_UPDATE",
  "requestId": null,
  "data": {
    "documentId": "10086",
    "clientInstanceId": "36fa3dc2-dc84-4cab-a9a2-0cf3440c167f",
    "clock": "174",
    "cursor": {
      "anchor": "<base64 Y.RelativePosition>",
      "head": "<base64 Y.RelativePosition>"
    },
    "status": "ACTIVE"
  }
}
```

规则：

- 每个 `clientInstanceId` 的 `clock` 单调递增；只保留最新状态。
- server 从认证上下文补充并覆盖 `userId/displayName/avatar/color` 等身份字段，不能信任客户端冒充字段。
- 单帧不超过 8 KiB；活动时最多 20 Hz，空闲时降频。
- presence 队列可合并或丢弃旧值；不 ACK、不写 PostgreSQL operation log。
- 断开/LEAVE 时 server 广播 `PRESENCE_REMOVE`；进程崩溃时依靠连接清理和 Redis TTL 收敛。
- Redis 只保存 Workspace 粗粒度在线摘要，不逐 cursor 写入。
- anchor/head 使用 Y.RelativePosition 编码，不使用普通字符 offset。

---

## 10. 背压与慢客户端

### 10.1 入站

- 每连接和每用户使用 token bucket 限制控制帧、update 次数与 bytes/s。
- 超过短时 burst 返回 `RATE_LIMITED`；持续滥用关闭连接。
- 在完整 payload 分配前检查声明长度；累计连接级 in-flight bytes 有上限。
- Viewer/Commenter 发送 `CLIENT_UPDATE` 返回 `READ_ONLY`，并记录安全指标。

### 10.2 出站优先级

```text
P0：ERROR、ACK、权限撤销、心跳
P1：文档 SERVER_UPDATE、SYNC 控制
P2：Presence（只保留每客户端最新值）
```

每连接维护 byte budget，而不是无限消息数队列。初始建议：

- soft limit 2 MiB：停止/合并 presence，记录 slow consumer。
- hard limit 8 MiB 或 oldest update 等待超过 10 秒：发送 `RESYNC_REQUIRED/SLOW_CONSUMER`，随后关闭。
- document update 不允许从队列中间静默删除；如果无法完整交付，整条连接转 resync。

阈值为配置基线，压测后再调。必须暴露 queue bytes、drop presence、slow disconnect 和 delivered bytes/s 指标。

### 10.3 跨节点 fan-out

R0.3 owner 对每个订阅该文档的 gateway 只发送一份 update，gateway 本地 fan-out 到连接。owner 不按远端浏览器连接逐条 RPC。gateway 对同一文档检查 `serverSeq` 连续性；发现 gap 时暂停该文档 fan-out 并向 owner catch-up/要求客户端 resync。

---

## 11. 权限变更与 owner 切换

### 11.1 权限撤销

JOIN 记录 `permissionVersion`。成员/文档权限变更后：

1. 控制面提交 PostgreSQL 并发布 `PermissionChanged`。
2. owner 收到事件后重新计算受影响连接；事件丢失时由短 TTL/周期复核兜底。
3. EDIT 降为 VIEW：发送 `PERMISSION_CHANGED {accessMode:"VIEW"}`，之后拒绝 update。
4. READ 被撤销：发送 `DOCUMENT_NOT_ACCESSIBLE`，清理 presence，以 close code `4403` 关闭。

撤权前已 durable ACK 的 update 不回滚；撤权后到达但尚未提交的 update 必须在权限检查中拒绝。

### 11.2 owner epoch 切换

- browser 发送 header 中的 `ownerEpoch` 是路由提示，不是授权值。
- gateway/owner 发现旧 epoch 时刷新 route；能在内部无损恢复则无需浏览器重连。
- 无法证明连续性时发送 `RESYNC_REQUIRED`。
- 旧 owner 的 PostgreSQL fencing 条件失败后必须停止接受写入；绝不能靠“客户端带了旧 epoch”继续写。
- Nacos 只发现节点，PostgreSQL lease + epoch 才是 owner 正确性根基。

---

## 12. 错误模型与 close codes

### 12.1 ERROR frame

```json
{
  "v": "0.1",
  "type": "ERROR",
  "requestId": "68531a15-b1c0-4743-a116-9d8101369ff6",
  "data": {
    "code": "RESYNC_REQUIRED",
    "message": "Local stream position can no longer be resumed incrementally.",
    "retryable": true,
    "retryAfterMs": 0,
    "documentId": "10086",
    "details": {}
  }
}
```

生产环境 `message/details` 不暴露表名、node IP、stack trace、权限存在性或 token。客户端按稳定 `code` 分支，不解析 message。

### 12.2 应用错误码

| Code | Retryable | 连接处理 | 客户端动作 |
|---|---:|---|---|
| `PROTOCOL_VERSION_UNSUPPORTED` | 否 | close 4406 | 刷新/升级客户端 |
| `MALFORMED_CONTROL_FRAME` | 否 | 视次数 close 4400 | 报告客户端 bug |
| `CONTROL_FRAME_TOO_LARGE` | 否 | close 4400 | 缩小帧 |
| `INVALID_BINARY_HEADER` | 否 | close 4400 | 报告客户端 bug |
| `INVALID_BINARY_KIND` | 否 | 可立即 close | 修正方向/kind |
| `CHECKSUM_MISMATCH` | 可有限重试 | 丢弃该帧 | 从 pending 重发 |
| `UPDATE_TOO_LARGE` | 否 | 保持连接 | 拆分用户动作/报告 |
| `AUTH_REQUIRED` | 否 | close 4401 | 连接状态异常；重新获取 ticket 建连 |
| `AUTH_INVALID_OR_EXPIRED` | 是 | HTTP 拒绝升级或 close 4401 | 获取新 ticket |
| `JOIN_REQUIRED` | 否 | 保持连接 | 完成 JOIN |
| `ONE_DOCUMENT_PER_CONNECTION` | 否 | 保持连接 | 新开连接 |
| `DOCUMENT_NOT_ACCESSIBLE` | 否 | close 4403 | 返回文档列表；不区分不存在/无权 |
| `READ_ONLY` | 否 | 保持连接 | 切只读并保留未发送草稿供用户处理 |
| `PERMISSION_CHANGED` | 视新权限 | 保持或 close | 更新 UI |
| `IDEMPOTENCY_KEY_REUSED` | 否 | close 4409 | 停止该 provider，报告数据损坏 |
| `RATE_LIMITED` | 是 | 通常保持 | 等待 `retryAfterMs` |
| `NOT_OWNER` | 是 | 通常内部吸收 | gateway 刷新路由 |
| `STALE_OWNER_EPOCH` | 是 | resync/重路由 | 暂停发送，按指令重连 |
| `RESYNC_REQUIRED` | 是 | subscription 暂停 | 保留 pending，重新 JOIN |
| `SLOW_CONSUMER` | 是 | close 4429 | 重连并 snapshot/delta |
| `PERSISTENCE_UNAVAILABLE` | 是 | 可保持或 close 4503 | update 无 ACK，保留并重试 |
| `SERVER_OVERLOADED` | 是 | close 4503 | 指数退避 |
| `DOCUMENT_QUARANTINED` | 否 | close 4500 | 禁止编辑，联系恢复流程 |
| `INTERNAL_ERROR` | 是 | close 4500 | 退避；用 traceId 报障 |

### 12.3 WebSocket close code

| Close code | 含义 |
|---:|---|
| `1000` | 正常 LEAVE/关闭 |
| `4400` | 协议/帧错误 |
| `4401` | 未认证或 ticket 失效 |
| `4403` | 无访问权限 |
| `4406` | 协议版本不支持 |
| `4408` | 握手后 JOIN/心跳超时 |
| `4409` | 幂等身份冲突或非法状态 |
| `4429` | 限流/慢消费者 |
| `4500` | 服务端内部或文档隔离 |
| `4503` | 暂时不可用/过载 |

close reason 保持简短（只放稳定 code），详细信息尽量先用 ERROR frame 发送。

---

## 13. 状态机

### 13.1 连接状态

```mermaid
stateDiagram-v2
    [*] --> DISCONNECTED
    DISCONNECTED --> CONNECTING: open socket
    CONNECTING --> AUTHENTICATED: ticket consumed + HTTP 101 + HELLO
    CONNECTING --> RETRY_WAIT: HTTP auth failure/network loss
    AUTHENTICATED --> CLOSING: fatal error/user close
    AUTHENTICATED --> RETRY_WAIT: network loss/retryable close
    RETRY_WAIT --> CONNECTING: backoff elapsed
    CLOSING --> DISCONNECTED: socket closed
    AUTHENTICATED --> DISCONNECTED: normal close
```

升级前没有 WebSocket 业务帧。gateway 内部若发现连接缺少已认证 ticket context，立即以 `AUTH_REQUIRED` 关闭，不能尝试匿名降级。

### 13.2 单文档 subscription 状态

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> JOINING: send JOIN
    JOINING --> CATCHING_UP: JOIN_ACCEPTED + SYNC_BEGIN
    CATCHING_UP --> LIVE: SYNCED / buffer flushed / JOIN_READY
    LIVE --> RESYNCING: gap / slow queue / owner change
    RESYNCING --> CATCHING_UP: new sync plan
    LIVE --> READ_ONLY: permission downgrade
    READ_ONLY --> RESYNCING: permission restored + rejoin
    LIVE --> LEAVING: LEAVE
    READ_ONLY --> LEAVING: LEAVE
    LEAVING --> IDLE: LEAVE_OK
    JOINING --> FAILED: inaccessible/quarantined
    CATCHING_UP --> FAILED: checksum/schema/fatal error
    FAILED --> [*]
```

`CLIENT_UPDATE` 只允许在 `LIVE` 且 access mode 至少为 `EDIT` 时发送/接受。

---

## 14. 时序图

### 14.1 建连、catch-up 与正常编辑

```mermaid
sequenceDiagram
    participant B as Browser/Yjs
    participant G as Java Realtime
    participant O as Java Owner
    participant DB as PostgreSQL

    B->>G: WebSocket Upgrade (one-time ticket, subprotocol v0.1)
    G->>G: atomically consume ticket before HTTP 101
    G-->>B: HELLO(connectionId, userId, limits)
    B->>G: JOIN(documentId, clientInstanceId, lastSeenSeq)
    G->>O: route JOIN + authenticated context
    O->>DB: permission + stream head
    DB-->>O: access, epoch, high watermark H
    O-->>B: JOIN_ACCEPTED + SYNC_BEGIN(target=H)
    O-->>B: SNAPSHOT? + SERVER_UPDATE*(ascending)
    O-->>B: SYNC_END(H)
    B->>O: SYNCED(H)
    O-->>B: buffered updates > H + JOIN_READY
    B->>B: persist pending envelope in IndexedDB
    B->>G: CLIENT_UPDATE(clientInstanceId, clientSeq, bytes)
    G->>O: validated opaque bytes
    O->>DB: fence + allocate serverSeq + insert operation
    DB-->>O: COMMIT(serverSeq)
    O-->>B: ACK(COMMITTED, serverSeq)
    O-->>G: SERVER_UPDATE once per subscribed gateway
    G-->>B: local fan-out
    B->>B: delete pending only after ACK
```

### 14.2 commit 后 ACK 丢失

```mermaid
sequenceDiagram
    participant B as Browser
    participant O1 as Old Owner
    participant DB as PostgreSQL
    participant O2 as New Owner

    B->>O1: CLIENT_UPDATE(instance=A, seq=83)
    O1->>DB: append operation
    DB-->>O1: COMMIT serverSeq=4251
    Note over O1,B: ACK lost / O1 crashes
    B->>O2: reconnect + JOIN(lastSeenSeq)
    O2->>DB: load snapshot + operations
    O2-->>B: catch-up includes serverSeq 4251
    B->>O2: resend pending (A,83,same bytes)
    O2->>DB: insert hits unique(document,A,83)
    DB-->>O2: existing serverSeq=4251, checksum matches
    O2-->>B: ACK(DUPLICATE,4251)
    B->>B: remove pending
```

### 14.3 owner 故障转移

```mermaid
sequenceDiagram
    participant B as Browser
    participant G as Gateway
    participant O1 as Owner epoch 7
    participant DB as PostgreSQL
    participant O2 as Candidate

    O1--xDB: lease renewal fails / partition
    O2->>DB: acquire expired lease, epoch 8
    DB-->>O2: success
    O2->>DB: restore VALID snapshot + op log
    O2-->>G: owner ready(document, epoch 8)
    G->>O2: rebind stream from last delivered seq
    O1->>DB: stale append with epoch 7
    DB-->>O1: affected rows = 0
    O1->>O1: self-demote and stop writes
    alt gateway proves continuous catch-up
        G-->>B: updates continue
    else gap/buffer lost
        G-->>B: ERROR RESYNC_REQUIRED
        B->>G: JOIN(lastSeenServerSeq)
    end
```

---

## 15. Java 与 TypeScript codec 的边界

实时热路径：

```text
Browser Yjs
  → Java Netty frame validation/auth/rate limit
  → Java owner dedupe/fencing/PostgreSQL commit
  → Java ACK + fan-out
```

异步路径：

```text
snapshot/materialize trigger
  → Java 读取 base snapshot + operation range
  → TypeScript codec merge/load Y.Doc/GC/materialize/validate
  → Java 校验响应 checksum/watermark并写 VERIFYING snapshot
  → Java 重新校验后置 VALID / 发布 projection event
```

codec service：

- 不接受浏览器连接，不签发 ACK，不分配 `serverSeq/epoch`。
- 不拥有 operation log，不直接写其他服务数据库。
- 可直接注册 Nacos；不需要无业务价值的 Java wrapper。
- 暂停时实时编辑继续，指标显示 snapshot/materialize backlog。
- 返回结果必须绑定 `documentId/baseSeq/targetSeq/schemaVersion/checksum`，Java 拒绝错配或过期结果。

---

## 16. 兼容性与升级规则

### 16.1 版本协商

- 子协议名称带完整线版本：`concordia-cloud-cowork.realtime.v0.1`。
- JSON `v` 与 binary header `major/minor` 必须和已协商子协议一致。
- v0.x 仍按严格兼容规则开发；破坏语义的修改发布 `v0.2`，不偷偷改变 v0.1。
- 服务端至少在一个迁移窗口同时支持当前版和上一版，具体窗口由发布策略记录。

### 16.2 向后兼容规则

- JSON 新增可选字段是兼容变更；接收者必须忽略未知字段。
- 删除/改名字段、改变字段含义、把可选改必需是破坏性变更。
- enum 新值只有在接收方有 `UNKNOWN`/安全 fallback 时才兼容；权限类未知值一律 fail closed。
- binary header 用 `headerLength` 支持尾部扩展；v0.1 接收者只在明确协商的 minor 内跳过未知扩展。
- reserved flag 必须为 0。需要接收者理解的新 flag/kind 必须通过新版本或 feature negotiation。
- 不复用已发布 error code、kind、flag bit 表达不同语义。

### 16.3 升级步骤

1. 在 `backend/protocol` 与前端包中加入新 schema/codec 和 golden vectors。
2. Java server 先部署双版本解析与指标，仍默认选择旧版。
3. 部署支持新版本的 web，按小比例请求新 subprotocol。
4. 对比 ACK latency、protocol errors、resync rate 和收敛测试。
5. 全量新版本后保留旧版一个窗口，最后通过明确发布说明移除。

R0.4 以后是否改 Protobuf必须以 JSON 控制帧的实测 CPU/带宽为依据；切换本身属于新线协议版本。

---

## 17. 可观测性要求

日志关联字段：`traceId`、`connectionId`、`documentId`（可采样/脱敏）、`clientInstanceId`、`clientSeq`、`serverSeq`、`ownerEpoch`、稳定 error code。不得记录 update payload、ticket/JWT 或 presence 中的用户输入文本。

最低指标：

- `ws_connections{node,state}`
- `ws_handshake_total{result,version}`
- `ws_control_frame_total{type,result}`
- `ws_inbound_bytes_total` / `ws_outbound_bytes_total`
- `ws_connection_outbound_queue_bytes`
- `ws_slow_consumer_disconnect_total`
- `document_update_received_total`
- `document_update_deduplicated_total`
- `document_update_rejected_total{reason}`
- `document_persist_latency_seconds`
- `document_ack_latency_seconds`
- `document_resync_required_total{reason}`
- `presence_updates_dropped_total`
- `stale_epoch_rejected_total`
- `snapshot_backlog_total` / `projection_lag_seconds`

P95/P99 从 histogram 在监控端计算，不在应用实例中预聚合后再求平均。

---

## 18. 测试矩阵

| 场景 | 注入/操作 | 必须观察到的结果 | 层级 |
|---|---|---|---|
| 正常首次 JOIN | 空文档、`lastSeen=0` | ticket upgrade→SYNC→LIVE；两端 Y.Doc 一致 | E2E/Playwright |
| Delta catch-up | 客户端落后 10 ops | 严格升序回放，无 gap，进入 LIVE | 集成 |
| Snapshot catch-up | 水位早于保留窗口 | snapshot + delta 后 hash 一致 | 集成/E2E |
| update 重复 | 同 envelope 发 2～10 次 | 一行 operation；后续 `DUPLICATE` ACK | DB 集成 |
| 幂等键误用 | 相同 identity、不同 bytes | `IDEMPOTENCY_KEY_REUSED`，不覆盖旧行 | 安全测试 |
| commit 前 kill | 在事务提交前终止 owner | 无 ACK；新 owner 重发后仅一次生效 | chaos |
| commit 后 ACK 前 kill | commit 后暂停/kill | 重连 catch-up；重发返回原 serverSeq | chaos |
| update 乱序 | 打乱不同 clientSeq/Yjs updates | 服务端各存一次；最终 Y.Doc 收敛 | 属性测试 |
| live gap | gateway 丢弃一个内部序号 | 不静默继续；触发 catch-up/resync | 集成 |
| 多标签页 | 同 user/device，不同 instance | 不误去重，presence 独立 | E2E |
| 页面崩溃恢复 pending | IndexedDB 留旧 instance envelope | 原身份重发并安全 ACK | E2E |
| Viewer 写入 | Viewer 发送 CLIENT_UPDATE | `READ_ONLY`，DB 零新增，安全指标 +1 | 安全集成 |
| 权限撤销 | LIVE 时将 Editor 降为 Viewer | 收到权限事件，后续 update 被拒 | E2E |
| 无权/不存在文档 | 猜测 documentId | 同一 `DOCUMENT_NOT_ACCESSIBLE`，不泄露存在性 | 安全测试 |
| checksum 错 | 翻转 payload bit | 帧不入库，返回 checksum error | codec/unit |
| 超大 update | 超过公告 max bytes | 分配受控、拒绝、不影响其他连接 | 集成/负载 |
| malformed header | fuzz magic/length/kind/flags | 无 OOM/越界；确定错误或 close | fuzz/property |
| Presence 洪峰 | 100 Hz cursor | 限频/合并；正文 ACK 不受阻 | 负载 |
| 慢消费者 | 暂停读取 socket | presence 丢弃；硬阈值 resync/close；他人正常 | 负载 |
| 数据库短暂不可用 | Toxiproxy 增加错误/延迟 | 不发 ACK；pending 保留；恢复后可重试 | chaos |
| owner split-brain | 旧 owner 暂停后恢复 | epoch 旧写被 DB 拒绝并自降级 | chaos |
| codec service 停机 | 停 TS codec 10 分钟 | 编辑/ACK 正常；仅 backlog/搜索延迟 | 集成 |
| 协议版本不匹配 | 只请求 v0.2 | 4406，无模糊降级 | 契约测试 |
| 未知 JSON 可选字段 | 添加 future 字段 | v0.1 正常忽略 | 契约测试 |
| server 重启恢复 | 已 ACK 后重启 | snapshot+log 恢复 hash 相同，ACK 数据为零丢失 | 集成/chaos |

每次发布协议修改至少运行：binary codec golden vectors、JSON schema contract、PostgreSQL dedupe crash-window、两个浏览器 E2E、slow consumer 测试。

---

## 19. 推荐实现顺序

### R0.1：先跑通但不伪造耐久承诺

1. JSON envelope、HELLO/JOIN/PING/ERROR codec 与 ticket upgrade。
2. 64-byte binary header 的 Java/TypeScript golden vector。
3. 单 JVM `DocumentSession`、两浏览器 Yjs update fan-out。
4. Presence、Viewer 拒写、帧大小和基本 byte budget。
5. 此时若尚未落 PostgreSQL，ACK 必须显式命名为实验性 `RECEIVED`，不能称 durable；进入 R0.2 时删除该语义。

### R0.2：完成本文核心保证

1. operation/stream head 唯一约束。
2. commit 后 ACK 与 `DUPLICATE` 返回原序号。
3. JOIN high watermark、CATCHING_UP buffer、snapshot/delta。
4. IndexedDB pending outbox 和崩溃窗口测试。
5. 异步 codec snapshot/materialize；codec 下线降级测试。

### R0.3：分布式化

1. gateway ↔ owner gRPC 双向流另立内部协议。
2. route cache、Nacos discovery、PostgreSQL lease/epoch/fencing。
3. 每 gateway 一份跨节点 update + 本地 fan-out。
4. owner kill、旧 owner 复活、gateway gap 与自动 resync 测试。

任何阶段如果重复、断线、ACK 丢失或慢客户端测试不通过，先修协议，不继续增加 RocketMQ、Elasticsearch 或更多微服务。
