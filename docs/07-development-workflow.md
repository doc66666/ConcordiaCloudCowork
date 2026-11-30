# ConcordiaCloudCowork 开发与质量流程

> 状态：Draft v0.1  
> 目标：让每一项技术最终都形成“写过、测过、失败过、修过、能解释”的证据

## 1. 基本工作单位

每个 issue 只承载一个可验证结果，例如：

- “刷新令牌重复使用时撤销整个 token family”；
- “operation 已提交但 ACK 丢失时安全重发”；
- “旧 owner epoch 无法写入 stream head”；
- “Search consumer 忽略较旧 aggregateVersion”。

避免使用“完成用户模块”“完成微服务”“优化性能”这种无法明确验收的标题。

## 2. 标准开发循环

### Step 1：写场景

在 issue 中写：

- 用户/调用方是谁；
- 正常输入和预期输出；
- 至少三个失败场景；
- 哪些内容明确不在本 issue。

### Step 2：写不变量

示例：

- 同一 Workspace 内邮箱邀请在 `PENDING` 状态只能有一条。
- 客户端收到 ACK 后，任何进程重启不能让 operation 消失。
- 相同 `(documentId, clientInstanceId, clientSeq)` 只能产生一个 `serverSeq`。
- 同一 campaign 的 confirmed reservation 不超过库存。

如果一句话无法写出不变量，通常说明需求还没有理解清楚。

### Step 3：设计接口和数据

- 更新 OpenAPI、WS 协议、事件 schema 或数据库草案。
- 判断是否需要 ADR。
- 先列索引、唯一约束和事务边界。
- 明确超时、重试和幂等语义。

### Step 4：先写测试轮廓

不强制所有功能严格 TDD，但在实现前至少列出：

- 单元测试；
- 集成测试；
- 越权/错误输入；
- 重复与并发；
- 必要的故障测试。

### Step 5：最小实现

- 只实现本 issue 的行为。
- 不顺便引入未来组件。
- 不创建没有当前调用方的抽象层。
- 不在 EventLoop、事务或锁内做不受控远程调用。

### Step 6：可观察性

至少判断是否需要：

- 一个结构化日志事件；
- 一个 counter；
- 一个 latency histogram；
- 一个队列/backlog gauge；
- 一个 trace span 或 operation ID。

不得记录密码、JWT、refresh token、Yjs bytes、预签名 URL 或完整文档正文。

### Step 7：失败验证

让功能主动经历至少一种失败：重发、超时、依赖停机、进程 kill、数据库冲突或权限撤销。

### Step 8：复盘与文档

记录：

- 最初假设；
- 实际问题；
- 如何定位；
- 最终方案；
- 已知限制；
- 后续是否形成 ADR/benchmark/runbook。

## 3. Definition of Ready

一个 issue 可以开始编码前，应满足：

- 有清晰场景和非目标；
- 有可验证的不变量；
- 上游接口和数据所有者明确；
- 没有未解决的破坏性公共契约变更；
- 依赖组件已经存在，或本 issue 明确包含引入步骤；
- 能说明完成后如何演示。

## 4. Definition of Done

- 代码由作者理解并能从入口讲到持久化/输出。
- 正常和关键失败路径有测试。
- 数据库迁移可从空库执行。
- API/事件/协议文档与实现一致。
- 新日志、指标不会造成高基数或泄密。
- 依赖停机行为明确：失败、重试、降级或积压。
- README/runbook 中的运行步骤已亲自执行。
- 没有把设计目标写成实测成果。

## 5. Git 与提交约定

### 5.1 分支

当前仓库的实际约定（2026-10-22）如下；完整记录见[测试与分支索引](testing/README.md)：

```text
backend/development                    日常开发入口
backend/testing-主题-时间戳              每次独立验收及原始报告
backend/workspace-foundation            已完成的早期里程碑，保留
main                                   初始基线，本次不改默认分支
archive/tests/*                        附注标签，固定历史测试提交
```

现有四个远端 `backend/testing*` 分支作为归档保留，不覆盖、不重命名、不删除；新的结果另开分支。测试通过不代表应把整个日志目录合并到开发分支，只移入经检查的通用工具并说明来源。标签不移动，旧提交不 squash/rebase，推送不使用 force 或 `--all`。

需要新的功能/实验分支时，从 `backend/development` 创建、约定名称与范围；实验先形成结论和架构决策再决定纳入，不因为创建了实验就默认改变正式设计。

### 5.2 提交

推荐 Conventional Commits 子集：

```text
feat(auth): rotate refresh token on use
fix(collab): return original server sequence for duplicate update
test(realtime): cover commit-before-ack crash window
docs(adr): record owner fencing decision
perf(gateway): batch fan-out writes per event loop
```

一个提交尽量保持可构建。数据库迁移和对应代码应在同一可审查变更中。

## 6. Java 编码边界

- 默认构造器注入。
- Controller 只做协议转换、校验和调用 application service。
- application service 编排 use case；领域规则不散落在 Controller/Mapper。
- MyBatis SQL 明确列名，不使用 `SELECT *`。
- 外部接口模型、应用命令和数据库对象分开；不把表实体直接返回 API。
- 跨服务不共享 DAO、MyBatis Mapper 或数据库实体 jar。
- 通用库只容纳稳定的协议/观测能力，不创建万能 `common` 模块。
- 使用 `Clock`、ID generator 等可替换依赖保证测试确定性。
- 线程池必须命名、限定队列、定义拒绝策略并暴露指标。
- Netty EventLoop 禁止 JDBC、文件 IO 和阻塞 RPC。

## 7. REST 质量规则

- 契约以 OpenAPI 为准。
- 错误使用 RFC 9457 Problem Details 风格。
- 创建返回 `201` 和 `Location`；异步接受使用 `202`。
- PATCH 明确使用 JSON Merge Patch 或专用 action endpoint，不混合语义。
- 列表默认 cursor pagination。
- 重要写操作支持 `Idempotency-Key`。
- 日志和错误不得暴露资源是否存在给无权限用户。

详细规则见 [REST API 约定](05-api-conventions.md)。

## 8. 数据库质量规则

- 所有 schema 变更使用 Flyway，仅向前迁移。
- 生产式迁移不修改已发布 migration 文件。
- 业务唯一性由数据库唯一约束兜底。
- 所有多租户资源查询显式包含 `workspace_id`。
- 索引以查询和数据分布为依据，通过 `EXPLAIN ANALYZE` 验证。
- 禁止在数据库事务中等待 codec、MQ、ES 或对象存储。
- Outbox 与业务状态在同一本地事务写入。
- 消费幂等以唯一键保证，不使用“先查再插”作为唯一保护。

## 9. 消息质量规则

- 事件使用统一 envelope，包含 `eventId/schemaVersion/aggregateId/aggregateVersion/occurredAt/traceId`。
- producer 默认假设发送可能失败或结果未知。
- consumer 默认假设同一消息可能重复、延迟和乱序。
- retry 必须有上限与退避；不可恢复消息进入 DLQ 并有处理手册。
- 不把包含大段正文/Yjs bytes 的事件发送到 MQ；传 projection 或 object reference。
- 新事件版本优先向后兼容增加字段，删除/改义需要新 schemaVersion。

## 10. 测试层次

### 10.1 单元测试

覆盖状态机、不变量、权限矩阵、退避和选择算法。不得为了覆盖率 mock 所有内部方法。

### 10.2 集成测试

使用 Testcontainers 运行真实 PostgreSQL/Redis/RocketMQ 等依赖。重点测试 SQL、索引、事务、序列化和网络边界。

### 10.3 契约测试

- OpenAPI response/schema。
- gRPC proto 兼容。
- 事件 schema producer/consumer compatibility。
- TypeScript codec 与 Java client 的 fixture。

### 10.4 E2E

Playwright 至少覆盖登录、创建文档、双人编辑、断网重连和权限撤销。

### 10.5 故障测试

每个可靠性承诺都对应一个明确故障窗口。不能只在正常关闭下验证恢复。

### 10.6 性能测试

先固定 workload，再比较变更；禁止把不同数据量、文档大小或错误率的结果直接对比。

## 11. AI 使用协议

默认请求方式：

```text
请不要直接给完整实现。
先检查我的设计，指出不变量、边界条件、测试场景和可能的错误。
如果需要代码，只给最小接口或伪代码。
```

推荐使用 AI：

- 解释官方文档；
- 对设计提出反例；
- 评审自己写的代码；
- 根据日志给排查树；
- 补充测试场景；
- 检查文档和实现是否矛盾。

谨慎使用 AI：

- 认证、加密、分布式锁、协议 codec；
- 大段业务实现；
- 未理解的 Maven/Spring 配置；
- 性能结论。

每段接受的 AI 代码都必须能逐行解释、补测试并由自己重写关键部分。

## 12. 评审清单

### 功能

- 是否满足明确场景？
- 无权限、重复、空值、边界值如何处理？

### 并发与可靠性

- 请求可能重复吗？
- 结果未知时能安全重试吗？
- 崩溃发生在每个持久化边界前后会怎样？
- 状态是否存在两个事实源？

### 性能

- 是否在热路径新增远程调用？
- 是否产生无界队列或高基数指标？
- 是否有 N+1 查询、大对象复制或阻塞 EventLoop？

### 安全

- workspace/document 权限是否在服务端检查？
- 是否泄露资源存在性、token、正文或内部地址？
- WebSocket ticket 是否短期、单次使用？

### 运维

- 如何观测成功、失败和积压？
- 依赖不可用时系统如何退化？
- 是否有迁移、回滚或重建方式？
