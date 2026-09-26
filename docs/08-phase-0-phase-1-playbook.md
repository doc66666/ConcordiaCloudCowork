# Phase 0–1 起步操作手册

> 状态：Draft v0.1  
> 使用方式：先完成 [Day 1 启动手册](10-day-1-bootstrap.md)，再严格按本清单逐项验收；Nacos 只做注册兼容性验证；Redis 从 Identity 阶段开始用于有 TTL 的限流/临时状态，但不保存认证事实；本阶段不引入 RocketMQ、Elasticsearch 或 Netty

## 1. 本阶段的完成结果

阶段结束时应得到：

```text
Browser
   ↓ REST
core-service（Java 21 / Spring Boot）
   ├── identity module
   ├── workspace module
   └── document module
          ↓
       PostgreSQL 18.6
          ↘
       Redis 8（限流/临时状态）
```

用户可以注册登录、创建 Workspace、邀请成员、创建并列出文档。编辑器页面暂时可以是空白占位。

## 2. 明确禁止提前加入

- 不拆 identity/workspace/document 为独立进程。
- 不依赖 Nacos 才能运行单体业务；允许通过 Compose 可选 profile 启动它并完成一次注册兼容性验证。
- 不使用 Redis 保存 access JWT、用户、凭据或 refresh-session 事实；Redis 只保存有 TTL 的限流和临时状态。
- 不加 RocketMQ/ES。
- 不写 WebSocket。
- 不加入 codec service。
- 不创建 Kubernetes 文件。
- 不开发预约、文件或 AI。

这些不是永久不做，而是避免在业务与测试基础尚未稳定时同时调试多个维度。

## 3. Task 0：开发环境

### 操作

- [ ] 安装 JDK 21 LTS，保留现有 JDK 25 但不作为项目编译基线。
- [ ] 配置 Maven toolchains 指向 JDK 21。
- [ ] 在 WSL2 中安装 Docker Engine 与 Compose plugin；Docker Desktop 仅作为可选替代。不要同时维护两个 Docker daemon/context。
- [ ] 明确 Java/JDK/IDEA 在 Windows 运行，PostgreSQL、Nacos 和后续中间件在 WSL Docker 运行。
- [ ] 验证 Git、Java、Maven、Node、npm、Docker、Compose。
- [ ] 设置 Git 用户信息和 UTF-8。
- [ ] 确认 D 盘有足够 Docker/项目空间。

### 验证记录

在 README 记录实际命令输出中的版本号，不记录机器用户名、IP 或秘密。

### 完成标准

- Maven compiler `release=21` 成功。
- `docker run hello-world` 成功。
- 一个最小 Spring Boot test 在本机通过。

## 4. Task 1：仓库骨架

### 推荐目录

```text
ConcordiaCloudCowork/
├─ pom.xml
├─ backend/
│  ├─ services/
│  │  └─ core-service/
│  ├─ shared-test-support/
│  └─ protocol/
├─ web/
├─ collab-codec-service/   # 暂时只有 README，不实现
├─ deploy/compose/
├─ tests/
└─ docs/
```

### Maven parent 基线

- Java release 21。
- Spring Boot/Spring Cloud/SCA 使用 dependency management，子模块不各自声明版本。
- 先建立最小 compatibility spike，验证 Boot/Cloud/SCA 官方矩阵中的候选三元组；通过后把精确版本集中写入父 POM。
- JUnit 5、AssertJ、Mockito、Testcontainers。
- Maven Enforcer：Java/Maven 版本和 dependency convergence。
- Spotless 或同类格式化工具，只选一种。
- JaCoCo 先生成报告，不设不合理的 100% 门槛。
- Maven Wrapper，保证其他机器使用一致 Maven。

### 提交

```text
chore(build): initialize Maven workspace and quality plugins
```

### 完成标准

- 根目录一条命令可构建所有 Java 模块。
- 空测试成功。
- CI 使用相同命令成功。

## 5. Task 2：配置与秘密

### 文件

- `application.yml`：非秘密默认值。
- `application-local.yml`：只放可公开本地配置。
- `.env.example`：变量名和无害示例。
- `.env`：gitignored。

### 规则

- DB 密码、JWT 私钥、对象存储 secret 不进入 Git。
- 测试密钥只能用于测试资源，名称明确标记。
- Spring profile 只表达环境差异，不复制整个配置文件。

### 完成标准

仓库历史和 `git status` 中没有真实 secret。

## 6. Task 3：PostgreSQL、可选 Nacos Compose 与 Flyway

### Compose 包含

- 默认启动 PostgreSQL 18.6 精确镜像 tag；进入 18.x 新修复版时走可重复的升级验证。
- Nacos 3.1.1 使用 `registry` profile 按需启动，先验证 Spring Cloud Alibaba 兼容性，不作为业务依赖。
- 明确 volume。
- health check。
- 数据库 UTF-8 编码，容器和 JDBC 会话时区为 UTC。
- 开发环境端口和资源限制。
- PostgreSQL/Nacos 数据使用 named volume，不 bind mount 到 Windows 盘。

### Flyway 初始迁移

```text
V001__create_identity_tables.sql
V002__create_workspace_tables.sql
V003__create_workspace_invitations.sql
V004__create_document_metadata_tables.sql
```

暂时不要创建 operation/snapshot/MQ/file/reservation 表。

### 测试

- 空库迁移成功。
- Testcontainers 中迁移成功。
- 重启服务不会重复建表。

### 完成标准

数据库可以被删除并只靠 migration 重建。

## 7. Task 4：应用骨架和模块边界

### 包结构示例

```text
com.concordia.cloudcowork.core
├─ identity
│  ├─ api
│  ├─ application
│  ├─ domain
│  └─ infrastructure
├─ workspace
├─ document
└─ platform
   ├─ security
   ├─ web
   ├─ persistence
   └─ observability
```

### 约束

- 模块只通过 application interface 或领域事件通信。
- workspace 不能直接使用 identity 的 Mapper。
- document 不能绕过 workspace permission interface 查询 member 表。
- 使用 ArchUnit/模块测试阻止非法依赖。

### 完成标准

三个业务模块可以清楚指出自己的表、API 和依赖方向。

## 8. Task 5：统一 HTTP 基础

### 先实现

- request/trace ID。
- RFC Problem Details 风格错误。
- Bean Validation。
- UTC 时间序列化。
- cursor pagination response。
- OpenAPI UI 仅在 local profile 开启。

### 测试

- 参数错误格式统一。
- 未认证、无权限、资源不存在不返回 HTML 错误页。
- 无权限用户不能通过错误差异推断敏感资源。

## 9. Task 6：Identity 最小闭环

### 数据

```text
user
user_credential
refresh_session
```

### 顺序

1. 邮箱规范化规则和唯一索引。
2. 密码 hash；不自研密码算法。
3. 注册。
4. 登录。
5. 第一次登录闭环即签发 RS256 access JWT，不实现临时 session token。
6. JWKS。
7. refresh token 使用至少 256 bit 的不透明随机值，只在 PostgreSQL 保存 SHA-256 hash。
8. refresh rotation。
9. reuse detection 和 token family 撤销。
10. logout 当前会话/全部会话。
11. Redis Lua 实现注册/登录 IP 与邮箱摘要维度限流；账号持久锁定仍写 PostgreSQL。

### Token 与 Redis 边界

- access JWT 默认 15 分钟，各资源服务本地验证 `kid/alg/iss/aud/exp/nbf/signature`，正常请求不查询 Redis。
- refresh token 通过 HttpOnly cookie 传递，Redis 不保存 refresh family。
- Redis key 必须带环境/模块/用途前缀并设置 TTL，邮箱/IP 只以不可逆摘要进入 key。
- Redis 不可用时，安全限流不能静默 fail-open；返回明确 `503` 并记录指标。
- 具体决定见 [ADR-0005](adr/0005-auth-token-and-redis-boundaries.md)。

### 必测

- 重复邮箱并发注册。
- 错误密码不区分用户是否存在。
- 过期/错误 issuer/audience JWT。
- refresh token 使用两次。
- logout 后 refresh 失败。
- Redis 并发限流不超发，TTL 正确；Redis 停机时登录不会绕过保护。

### 完成标准

OpenAPI auth endpoints 全部有集成测试，资源接口使用 Spring Security 验证 JWT。

## 10. Task 7：Workspace

### 数据

```text
workspace
workspace_member
workspace_invitation
```

### 顺序

1. 创建 Workspace 时同事务创建 Owner membership。
2. 查询自己的 Workspace。
3. Owner/Admin 发邀请。
4. 接受邀请。
5. 角色变更。
6. 移除成员。
7. 最后一个 Owner 保护。

### 权限矩阵

| 操作 | Owner | Admin | Editor | Viewer |
|---|---:|---:|---:|---:|
| 查看 Workspace | 是 | 是 | 是 | 是 |
| 邀请成员 | 是 | 是 | 否 | 否 |
| 修改普通成员角色 | 是 | 是，受限 | 否 | 否 |
| 移除成员 | 是 | 是，受限 | 否 | 否 |
| 转让/删除 Workspace | 是 | 否 | 否 | 否 |
| 创建文档 | 是 | 是 | 是 | 否 |

Admin 不能提升他人为 Owner，也不能移除最后一个 Owner。

### 必测

- 跨 Workspace 猜 ID。
- 重复邀请。
- 过期邀请。
- 被移除成员继续使用旧 access token。
- 并发移除/降级最后一个 Owner。

## 11. Task 8：Document metadata

### 数据

```text
document
document_permission（可以先只建接口，按需要落表）
```

### 接口

- 创建文档。
- 查询文档元数据。
- cursor 列表。
- 重命名。
- 归档/恢复。

### 规则

- 本阶段不保存正文。
- document 必须带 workspace_id。
- 标题不是未来 Yjs 正文的唯一事实源；明确标题是否属于元数据。
- 列表查询使用 `(workspace_id, status, updated_at, id)` 组合索引并验证执行计划。

### 必测

- Viewer 创建失败。
- 跨 Workspace 访问失败。
- cursor 稳定翻页，无重复/遗漏。
- 归档文档默认不出现在 active 列表。

## 12. Task 9：最小前端

### 只实现

- React + TypeScript + Vite。
- API client 和统一错误展示。
- 登录/注册。
- Workspace 列表和成员页。
- 文档列表。
- 空编辑器路由。

### 暂不实现

- 复杂响应式设计。
- 拖拽、主题系统、动画。
- Yjs、WebSocket 和离线缓存。

### 完成标准

可从浏览器完成 Phase 1 的主要业务流程，UI 简单但不会阻碍演示。

## 13. Task 10：Phase 1 总验收

### 自动化

- [ ] Maven 全量构建。
- [ ] 单元测试。
- [ ] PostgreSQL Testcontainers 集成测试。
- [ ] OpenAPI lint/结构验证。
- [ ] 核心安全 E2E。

### 手工演示

1. 注册用户 A/B。
2. A 创建 Workspace。
3. A 邀请 B 为 Viewer。
4. B 无法创建文档。
5. A 把 B 改为 Editor。
6. B 创建文档。
7. A 移除 B。
8. B 使用旧 token 访问该 Workspace 失败。

### 文档

- README 环境和启动命令。
- ER 图更新。
- OpenAPI 与实际响应一致。
- 本阶段复盘：最难问题、错误假设和技术债。

### 停止条件

只有上述流程和测试稳定后，才开始 Tiptap/Yjs 学习与实时服务。不得以“以后再补安全测试”为由提前进入 Netty。
