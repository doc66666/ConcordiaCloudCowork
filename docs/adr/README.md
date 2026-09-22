# Architecture Decision Records

ADR 记录已经接受、会影响后续实现的架构决策。讨论笔记和临时想法不属于 ADR。

## 编号与状态

```text
0001-language-and-yjs-boundary.md
0002-modular-monolith-first.md
0003-durable-ack-semantics.md
```

状态使用：`Proposed`、`Accepted`、`Superseded`、`Deprecated`。

## 模板

```markdown
# ADR-NNNN：标题

> 状态：Proposed  
> 日期：YYYY-MM-DD  
> 决策者：项目所有者

## 背景

要解决的问题、约束和已经出现的证据。

## 决策

一句明确、可执行的决定。

## 候选方案

### 方案 A

优点、缺点、失败模式。

### 方案 B

优点、缺点、失败模式。

## 后果

正面后果、代价、需要新增的测试和运维要求。

## 验证

如何通过测试、指标或实验确认决策有效。

## 复审条件

什么事实出现时应重新打开该决策。
```

## 首批 ADR

Phase 0 应亲自完成：

1. Java 后端与 Yjs/TypeScript codec 边界。
2. 模块化单体优先，再逐个提取微服务。
3. PostgreSQL、operation log、snapshot 与 projection 的事实源关系。
4. REST、WebSocket 与 RocketMQ 的链路边界。

## 已接受

- [ADR-0005：JWT 认证与 Redis 边界](0005-auth-token-and-redis-boundaries.md)
