# ConcordiaCloudCowork REST API 约定（v0.1 Draft）

> 状态：`Draft`  
> 适用阶段：Phase 1～4 的首版外部契约，按阶段逐步实现，后续版本保持向后兼容演进  
> 机器可读定义：[OpenAPI v0.1](./api/openapi-v0.1.yaml)  
> 实时协作：Yjs update、presence、ACK、重放和 owner 路由属于独立的实时协议，不在 REST OpenAPI 中定义。

## 1. 目标与边界

本文定义 ConcordiaCloudCowork 对浏览器暴露的控制面 HTTP API 约定。v0.1 覆盖：

- 注册、登录、刷新、登出和 JWKS；
- Workspace、成员与邀请；
- 文档元数据；
- 短时、单次使用的 WebSocket ticket；
- 评论线程的创建、读取、编辑、删除、解决与重新打开。

以下内容明确不属于本 API：

- Yjs 二进制 update；
- WebSocket JOIN、SYNC、ACK、ERROR、PING/PONG 控制帧；
- awareness/presence；
- snapshot、operation log、owner epoch 等内部协作实现；
- 服务间 gRPC、`collab-codec-service` 接口和领域事件。

REST API 返回文档元数据和评论元数据，但不把 CRDT 文档正文伪装成普通 JSON CRUD 资源。浏览器先通过 REST 获取 `ws-ticket`，随后按实时协议升级连接。

### 1.1 实现批次

OpenAPI v0.1 是首个兼容边界的**目标契约**，不表示 Phase 1 要一次实现全部 30 个 operation。严格按以下批次开放路由：

| 阶段 | 本阶段实现的公开能力 |
|---|---|
| Phase 1 | Auth、JWKS、Workspace、成员、邀请、文档元数据 |
| Phase 3 | `POST /documents/{documentId}/ws-tickets` |
| Phase 4 | 评论 CRUD、resolve 与 reopen |

尚未进入对应阶段的 operation 只保留在契约与设计中，不创建返回假数据的空 Controller。每次实现都以当前 OpenAPI 做契约测试。

## 2. 基础地址与版本

公开业务 API 使用路径版本：

```text
https://api.example.com/api/v1
```

标准发现端点不加业务版本前缀：

```text
https://api.example.com/.well-known/jwks.json
```

规则：

- `v1` 表示对外兼容边界，不等于当前文档的 `v0.1 Draft` 状态。
- 草案稳定前允许修改字段；进入 R0.1 后，破坏性修改必须升级路径大版本或提供迁移窗口。
- 向响应增加可选字段、增加新端点和增加可选请求字段通常视为兼容修改。
- 删除/重命名字段、改变字段语义、收紧枚举或改变认证方式属于破坏性修改。
- 客户端必须忽略不认识的响应字段；服务端默认拒绝不认识的请求字段，由实现和契约测试保持一致。

OpenAPI 中 `servers` 只给出本地和示例地址；部署时由环境配置实际域名。

## 3. 资源命名与 HTTP 语义

- 路径使用小写复数名词和 kebab-case，例如 `/documents/{documentId}/ws-tickets`。
- JSON 属性使用 lowerCamelCase。
- `GET` 只读且安全；`PUT` 表示完整替换；`PATCH` 表示部分更新；`DELETE` 必须幂等。
- 状态迁移若无法自然表达为资源更新，可使用动作子资源，例如 `/comments/{commentId}/resolve`。
- 创建成功返回 `201 Created`，并设置 `Location`。
- 更新成功返回最新资源和 `200 OK`；无响应体才使用 `204 No Content`。
- 异步任务仅在真正排队后返回 `202 Accepted`，不能用它掩盖同步失败。
- 当前文件树删除使用 `DELETE /api/v1/workspaces/{workspaceId}/nodes/{nodeId}?rowVersion=...`：物理删除节点及后代，成功 `200` + `ApiResponse<Boolean>`，重复删除旧 ID 返回 `404`。Core 同事务记录删除事件；跨服务断连和正文清理异步完成，不能把 `data: true` 解释为全部正文已清理。原规划的归档/204 语义未采用。

## 4. ID、时间与空值

### 4.1 ID

数据库可能使用 `BIGINT`，但 JSON 中所有业务 ID 均编码为十进制字符串，避免 JavaScript 超出安全整数范围：

```json
{
  "workspaceId": "20001",
  "documentId": "10086"
}
```

- ID 不表达顺序、租户或权限信息。
- 客户端不得自行构造或递增 ID。
- `clientInstanceId`、`traceId` 等协议标识可使用 UUID/十六进制字符串，但不能与业务 ID 混用。

### 4.2 时间

- API 时间使用 RFC 3339 UTC 字符串，例如 `2026-09-16T08:00:00.123Z`。
- 服务端持久化使用 PostgreSQL `TIMESTAMPTZ(3)`，数据库会话时区固定为 UTC。
- 过期判断以服务端时间为准；客户端倒计时仅用于展示。

### 4.3 空值与缺省

- “字段未提供”和“字段显式为 `null`”语义不同。
- `PATCH` 中未提供字段表示不修改；只有 schema 明确允许 `null` 时，`null` 才表示清空。
- 集合返回空数组，不返回 `null`。
- 可选字段无值时优先省略；需要表达业务上的“明确为空”时才返回 `null`。

## 5. 成功响应

成功响应直接返回资源或分页对象，不再套一层固定 `data` 信封：

```json
{
  "id": "10086",
  "workspaceId": "20001",
  "title": "系统设计",
  "status": "ACTIVE"
}
```

原因是 HTTP 状态、响应头和 schema 已经提供足够语义；统一信封会让生成客户端多一层无价值结构。跨请求关联使用 `X-Request-Id`，而不是放入每个业务响应体。

## 6. 统一错误：Problem Details

所有 HTTP 错误使用 RFC 9457 Problem Details，媒体类型为 `application/problem+json`：

```json
{
  "type": "https://api.concordia-cloud-cowork.example/problems/validation-failed",
  "title": "Request validation failed",
  "status": 422,
  "detail": "One or more fields are invalid.",
  "instance": "/api/v1/workspaces/20001/documents",
  "code": "VALIDATION_FAILED",
  "traceId": "01J7Z9P4W7JXK9A4B9F4V7W2AM",
  "errors": [
    {
      "field": "title",
      "reason": "must not be blank",
      "rejectedValue": ""
    }
  ]
}
```

字段约定：

- `type`：稳定、可文档化的问题类型 URI；客户端分支优先使用 `code`。
- `title`：面向开发者的简短摘要，不放动态数据。
- `status`：HTTP 状态码副本。
- `detail`：本次错误的安全描述，不包含堆栈、SQL、token 或内部地址。
- `instance`：发生错误的请求路径或可追踪实例 URI。
- `code`：ConcordiaCloudCowork 稳定错误码，使用 `UPPER_SNAKE_CASE`。
- `traceId`：可与日志关联的追踪 ID。
- `errors`：只用于字段级校验；`rejectedValue` 必须脱敏并可省略。

常用状态码：

| 状态 | 使用场景 |
|---:|---|
| 400 | JSON 无法解析、参数格式错误、缺失必要请求头 |
| 401 | access token 缺失、过期、签名或 issuer/audience 无效 |
| 403 | 身份有效但缺少动作权限；仅在不会泄露资源存在性时使用 |
| 404 | 资源不存在，或跨 Workspace 访问时隐藏资源存在性 |
| 409 | 唯一约束/状态冲突、邀请已接受、refresh reuse、版本冲突 |
| 412 | `If-Match` 与当前 ETag 不匹配 |
| 422 | 请求语法正确但字段或领域规则不合法 |
| 429 | 用户、Workspace 或资源维度触发限流 |
| 500 | 未预期服务端错误 |
| 503 | 必要依赖暂不可用；可带 `Retry-After` |

网关和业务服务必须输出相同 Problem schema。Spring 默认错误页、HTML 错误和原始异常不得越过网关。

## 7. 认证、令牌与会话

### 7.1 Access token

- 除注册、登录、刷新和 JWKS 外，默认使用 `Authorization: Bearer <access-token>`。
- access token 从第一次登录实现起即为 RS256 非对称签名 JWT，v0.1 默认有效期 15 分钟，不提供临时 session token。
- resource service 本地校验 `iss`、`aud`、`exp`、`nbf`、签名和允许的算法。
- JWT 至少携带稳定 `sub` 和会话标识；Workspace 角色不作为长期真相塞进 JWT。
- 浏览器只在内存中保存 access token，不使用 localStorage。
- 正常资源请求本地验签，不为每个 JWT 查询 Redis；初版 logout 后 access JWT 最多存活到 15 分钟到期。

### 7.2 Refresh token

- refresh token 是高熵不透明随机值，通过 `HttpOnly; Secure; SameSite=Lax/Strict` cookie 传递。
- 服务端只保存 token hash，并实现 family rotation 和 reuse detection。
- refresh token 是至少 256 bit 的随机不透明值，不使用 JWT，也不以 Redis 作为会话事实源。
- `/auth/refresh` 成功后轮换 refresh cookie；旧 token 再次出现时使整个 family 失效。
- `/auth/logout` 撤销当前 refresh session 并清除 cookie；重复登出应安全。
- cookie 认证端点必须校验 `Origin`，生产环境同时采用合适的 CSRF 防护。

### 7.3 JWKS

`GET /.well-known/jwks.json` 返回公开签名密钥。密钥通过 `kid` 轮换，旧公钥至少保留到所有已签发 access token 过期。

### 7.4 WebSocket ticket

浏览器不得把长期 JWT 放入 WebSocket query string。流程为：

1. 使用 Bearer token 调用 `POST /documents/{documentId}/ws-tickets`。
2. 服务端验证用户对文档至少有读取权限，并返回随机 ticket、过期时间和 WebSocket URL。
3. ticket 建议 30 秒内过期、只能消费一次，并绑定 `userId`、`documentId`、权限版本和可选 `clientInstanceId`。
4. Realtime Gateway 原子消费 ticket 后才完成升级。

ticket 属于秘密，不得写入日志、Problem Details、指标标签或浏览器持久存储。

## 8. Workspace 与文档权限

Workspace 基础角色：

```text
OWNER > ADMIN > EDITOR > VIEWER
```

动作权限是最终判断依据：

| 动作 | OWNER | ADMIN | EDITOR | VIEWER |
|---|:---:|:---:|:---:|:---:|
| 读取 Workspace/文档 | ✓ | ✓ | ✓ | ✓ |
| 创建/修改文档元数据 | ✓ | ✓ | ✓ |  |
| 编辑文档正文 | ✓ | ✓ | ✓ |  |
| 创建/修改自己的评论 | ✓ | ✓ | ✓ |  |
| 管理任意评论 | ✓ | ✓ |  |  |
| 邀请成员/修改角色 | ✓ | ✓ |  |  |
| 修改 OWNER / 删除 Workspace | ✓ |  |  |  |

文档级权限覆盖在后续版本加入时，应求值为明确动作 `READ/COMMENT/EDIT/MANAGE/SHARE`，而不是在各控制器里重复比较角色字符串。

安全规则：

- 每个租户资源查询必须带 `workspaceId` 边界；不能先按全局 ID 查询再在内存判断租户。
- 对跨租户 ID 猜测返回 `404`，避免泄露资源是否存在。
- 当前用户不能移除最后一名 OWNER，也不能通过单次角色修改让 Workspace 没有 OWNER。
- 权限变更增加 `permissionVersion` 并发布事件；已建立的实时会话必须降权或关闭。
- OpenAPI 中每个 operation 的 description 标出最低动作要求；服务端集成测试才是最终证据。

## 9. Cursor 分页

所有可增长列表使用 keyset/cursor pagination：

```http
GET /api/v1/workspaces/20001/documents?limit=20&cursor=eyJ2IjoxLC4uLn0
```

响应：

```json
{
  "items": [],
  "nextCursor": "eyJ2IjoxLC4uLn0",
  "hasMore": true
}
```

规则：

- `cursor` 是服务端签名或防篡改的不透明字符串；客户端不能解析或拼接。
- 默认 `limit=20`，范围 `1..100`。
- 游标必须编码稳定排序的完整位置，例如 `(createdAt, id)`。
- 同一分页链路中的过滤条件和排序不可变；游标应绑定这些条件。
- 没有下一页时省略 `nextCursor`，并返回 `hasMore=false`。
- 无效、过期或与过滤条件不匹配的 cursor 返回 `400 INVALID_CURSOR`。
- 第一版不承诺总数，避免昂贵且容易过时的 `COUNT(*)`。

## 10. 幂等性

资源创建类 POST 使用 `Idempotency-Key`：

```http
Idempotency-Key: 018f4ef5-8860-7b4d-97f2-2e82882eaf31
```

v0.1 要求该请求头用于：注册、创建 Workspace、发出邀请、创建文档、签发 WS ticket、创建评论。认证登录/刷新不使用通用幂等缓存，而由会话协议提供自己的重放保护。

服务端规则：

- key 在“调用者 + operation/route”范围内唯一；推荐 UUID/ULID，长度 8–128。
- 首次请求原子记录请求摘要和最终 HTTP 响应。
- 同 key、同规范化请求返回原状态码和等价响应，并可加 `Idempotency-Replayed: true`。
- 同 key、不同请求摘要返回 `409 IDEMPOTENCY_KEY_REUSED`。
- 并发处理中可等待首请求，或返回 `409 IDEMPOTENCY_REQUEST_IN_PROGRESS` 与 `Retry-After`。
- 最低保留 24 小时；具体 TTL 必须写入公开 API 文档。
- 5xx 是否缓存需要按失败点定义；未知提交结果不能盲目重新执行业务事务。
- 幂等记录不得保存明文密码、refresh token 或 WS ticket 日志副本；敏感响应需加密或采用引用存储。

`PATCH`/`DELETE` 的幂等性由资源语义和 ETag 保证，不要求该请求头。

## 11. 并发更新与 ETag

Workspace、成员、邀请、文档元数据和评论响应返回 `ETag`。修改请求应携带：

```http
If-Match: "7"
```

- ETag 可以由数据库 version 生成，但对外视为不透明强验证器。
- 缺失 `If-Match` 时，v0.1 草案允许服务端返回 `428 Precondition Required`；具体 operation 已在 OpenAPI 标注是否必需。
- 不匹配返回 `412 PRECONDITION_FAILED`，并由客户端重新获取最新资源。
- ETag 只用于 REST 元数据并发控制，不能替代 Yjs/operation log 的协作语义。

## 12. 输入校验与内容类型

- JSON 请求使用 `application/json`，UTF-8；错误响应使用 `application/problem+json`。
- 默认请求体上限由网关设置；大文件不经过这些 JSON API，而走预签名直传。
- 字符串在校验前做 Unicode 合理规范化，但密码不得静默 trim 或改变。
- 标题等用户文本保存原值并在展示层转义，不能依赖输入过滤防 XSS。
- 邮箱用于登录时按产品规则规范化；不要假定所有邮箱本地部分都不区分大小写。
- 未知枚举返回 `422`；客户端必须对未来响应枚举有安全 fallback。
- Base64 评论锚点有严格字节上限，解码失败返回 `422 INVALID_COMMENT_ANCHOR`。

## 13. 评论与 CRDT 锚点

评论线程通过 REST 管理，但锚点由 Yjs `RelativePosition` 提供：

```json
{
  "blockId": "block-01J7Z9...",
  "anchorStart": "base64...",
  "anchorEnd": "base64...",
  "quotedText": "被评论的原文",
  "body": "这里需要补充来源"
}
```

- `anchorStart`/`anchorEnd` 是 opaque Base64；REST 服务不得把它解释为普通字符下标。
- `quotedText` 用于展示和锚点失效后的人工定位，不是权限或一致性依据。
- materialize 后无法恢复锚点时，评论状态可变为 `ORPHANED`，但线程不自动删除。
- 普通作者可修改/删除自己的未锁定评论；管理员可管理任意评论。
- `resolve`/`reopen` 是幂等状态迁移；响应返回更新后的评论线程。

## 14. 请求追踪、限流与缓存

- 客户端可发送合法 `X-Request-Id`；否则边缘层生成。服务端始终回显最终采用的值。
- 不信任外部传入的 trace 上下文；网关按 OpenTelemetry 规则验证并传播。
- `429` 和临时 `503` 可返回 `Retry-After`（秒或 HTTP-date）。
- 用户私有响应默认 `Cache-Control: no-store`，特别是 auth、member、invitation 和 WS ticket。
- JWKS 可短时公开缓存，并使用 ETag；轮换时必须考虑缓存窗口。
- 列表接口可以在后续增加条件请求，但 v0.1 不依赖共享缓存正确性。
- 日志不得记录 Authorization、Cookie、密码、refresh token、邀请 token、WS ticket、评论锚点原始 bytes。

## 15. OpenAPI 维护规则

[openapi-v0.1.yaml](./api/openapi-v0.1.yaml) 是公开 REST 契约的机器可读事实源。开发循环：

1. 先修改 OpenAPI 和本约定；
2. lint OpenAPI，并检查 operationId 唯一；
3. 生成或更新客户端类型/接口桩；
4. 实现服务端；
5. 运行契约测试，验证状态码、Content-Type、Problem Details 和安全要求；
6. 提交实现与契约于同一变更。

每个 operation 必须具备：

- 稳定且唯一的 `operationId`；
- 明确安全方案和权限描述；
- 正常响应与主要错误响应；
- 请求/响应示例；
- 复用的 schema，而非复制粘贴同一模型；
- 对分页、幂等和并发控制请求头的声明。

推荐 CI 校验：

```powershell
npx --yes @redocly/cli lint docs/api/openapi-v0.1.yaml
npx --yes @openapitools/openapi-generator-cli validate -i docs/api/openapi-v0.1.yaml
```

生成代码只能作为边界层；不得把生成 DTO 直接作为领域实体或数据库实体。

## 16. v0.1 决策与待决项

已经确定：

- REST 与实时协议严格分离；
- Bearer access token + HttpOnly refresh cookie；
- WS 使用短时单次 ticket；
- Problem Details；
- cursor pagination；
- BIGINT ID 以字符串传输；
- 创建类 POST 使用 Idempotency-Key；
- ETag/If-Match 保护元数据并发修改；
- 跨租户资源隐藏为 404。

进入 Phase 1 实现前需要通过 ADR 或安全测试收敛：

- refresh cookie 的精确 `SameSite` 策略和 CSRF token 方案；
- 是否允许 Viewer 创建评论，或单独引入 Commenter/`COMMENT` 覆盖权限；
- 文档归档后的保留期、恢复端点和唯一标题规则；
- 邀请 token 的落地 URL、过期时间与邮件发送边界；
- ETag 缺失时统一采用 `428` 还是在 R0.1 先放宽；
- idempotency 记录的 TTL、敏感响应存储方式和清理任务。
