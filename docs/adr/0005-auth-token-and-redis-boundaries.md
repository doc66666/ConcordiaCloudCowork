# ADR-0005：JWT 认证与 Redis 边界

> 状态：Accepted  
> 日期：2026-09-21  
> 决策者：项目所有者

## 背景

Identity 从第一个可用版本就需要支持后续微服务本地验签、会话轮换、退出登录和暴力破解防护。如果先使用进程内 session，再切换 JWT 和 Redis，会改变接口、安全模型、测试和部署方式。

JWT、refresh session、Redis 又不能混成同一种“会话存储”：JWT 是有时效的签名声明；PostgreSQL 保存可审计的会话事实；Redis 适合有 TTL 的高频临时状态。

## 决策

### Access token

- 第一次实现注册/登录闭环时就签发非对称 `RS256` access JWT，不实现临时 session token。
- access token 默认有效期 15 分钟，响应给浏览器后只保存在内存。
- claims 至少包含 `iss`、`aud`、`sub`、`sid`、`jti`、`iat`、`nbf`、`exp`；`sub` 是十进制字符串形式的用户 ID。
- Workspace 角色和权限不写成长期 JWT 真相。
- JWT 带 `kid`，通过 JWKS 暴露公钥；私钥不进入 Git、Nacos 或 Redis。
- 各资源服务本地验签，不在每个请求中查询 Identity 或 Redis。

### Refresh token

- refresh token 使用至少 256 bit 的密码学随机不透明值，不使用 JWT。
- 浏览器只通过 `HttpOnly` cookie 携带 refresh token；生产环境启用 `Secure` 和合适的 `SameSite`/CSRF 策略。
- PostgreSQL `refresh_session` 只保存 SHA-256 hash，并实现 rotation、reuse detection 和 family revoke。
- logout 立即撤销 refresh family；已经签发的 access JWT 最多继续有效 15 分钟。初版不维护逐请求 JWT denylist。

### Redis

- Redis 从 Phase 1 进入本地基础设施，首个业务用途是注册/登录的 IP 与邮箱维度限流。
- 后续用途是权限短缓存、一次性 WebSocket ticket、粗粒度 presence 摘要和预约 hold。
- Redis 不保存用户、凭据、refresh-session 真相，不参与 access JWT 的正常验签，也不承担协作 owner/fencing。
- Identity 限流 key 必须带环境和模块前缀，对邮箱/IP 使用不可逆摘要，且每个业务 key 必须有 TTL。
- Java 只使用显式字符串/字节序列化；禁止 JDK 原生对象序列化和无边界 `KEYS` 扫描。

建议 key 形态：

```text
ccw:{env}:identity:rate:register:ip:{sha256}
ccw:{env}:identity:rate:login:ip:{sha256}
ccw:{env}:identity:rate:login:email:{sha256}
```

限流使用 Redis Lua 脚本保证“计数/补充、过期时间和判定”原子完成。PostgreSQL 中的 `failed_attempts/locked_until` 仍负责持久账号锁定，Redis 只负责入口流量保护。

## 候选方案

### 只使用服务端 session

起步简单，但资源服务每次鉴权需要共享 session 状态，后续拆分时必须整体替换，拒绝采用。

### Access 和 refresh 都使用 JWT

refresh JWT 仍需要服务端记录才能安全实现 rotation、logout 和 reuse detection，没有减少状态，反而扩大长期 bearer token 的泄漏面，拒绝采用。

### Redis 保存全部登录会话

会让 Redis 成为账号安全事实源，并使数据丢失或淘汰直接改变会话语义，拒绝采用。

## 后果

- Identity 初次闭环就必须完成 RSA key、`JwtEncoder`、资源服务验签、JWKS 和 refresh rotation，不能只返回占位 token。
- Redis 故障时，注册/登录限流不能静默绕过；接口返回可观测的 `503` 或依据明确的本地应急策略处理。
- Redis 丢失不会丢失用户、凭据或 refresh family；JWT 本地验签和 PostgreSQL 事实仍然成立。
- logout 不承诺立刻使所有 access JWT 失效，最长窗口由 15 分钟 TTL 限定。

## 验证

- 测试正确/错误签名、`kid`、issuer、audience、过期和时钟偏差。
- 测试 refresh rotation、旧 token reuse、family revoke 和并发刷新。
- 测试 Redis Lua 限流原子性、TTL、并发边界和 Redis 不可用时的失败行为。
- 停止 Redis 后，验证 PostgreSQL 数据完整，已签发 access JWT 仍能被资源服务本地验签。

## 复审条件

- 出现必须秒级吊销 access token 的合规要求。
- access token TTL 无法接受，且事件驱动禁用传播不能满足要求。
- Redis 从单节点演进为 Sentinel/Cluster，或迁移到 Valkey。
