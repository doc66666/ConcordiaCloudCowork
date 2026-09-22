# ConcordiaCloudCowork 开发文档索引

> 状态：v0.1 执行基线  
> 当前阶段：Phase 0 — 环境与工程骨架  
> 更新规则：代码、接口和数据结构发生变化时，同一提交必须更新对应文档

这组文档把根目录的总体调研拆成可以逐步执行、逐项验收的开发依据。根目录的《ConcordiaCloudCowork-调研与实施计划》解释“为什么这样设计”；本目录解释“现在具体做什么”。

## 建议阅读顺序

1. [从空目录到第一次启动](10-day-1-bootstrap.md)：分五关搭起 Windows IDEA + WSL Docker 开发底座，每关单独验收。
2. [项目章程](00-project-charter.md)：目标、边界、成功标准和不可违反的约束。
3. [分阶段路线图](01-roadmap.md)：从零开始到 R1.0 的顺序、工时和阶段门。
4. [微服务演进与拆分](02-microservice-evolution.md)：何时拆、先拆谁、如何迁移和回滚。
5. [总体架构](03-architecture.md)：最终架构、数据流、同步/异步边界和部署关系。
6. [数据模型](04-data-model.md)：表、索引、事实源、租户隔离和迁移顺序。
7. [REST API 约定](05-api-conventions.md)：路径、认证、分页、幂等和错误格式。
8. [实时协作协议](06-realtime-protocol.md)：WebSocket 帧、ACK、重连、回放和背压。
9. [开发与质量流程](07-development-workflow.md)：每个功能如何设计、编码、测试和验收。
10. [Phase 0–1 起步手册](08-phase-0-phase-1-playbook.md)：近期逐项验收的总清单，不代替 Day 1 命令手册。
11. [学习与自写代码计划](09-learning-and-review-plan.md)：知识补齐顺序和少量使用 AI 的协作方式。
12. [OpenAPI v0.1](api/openapi-v0.1.yaml)：首版可机读 REST 契约。

## 文档层级与冲突处理

若不同材料出现冲突，按以下优先级处理：

1. 已通过评审的 ADR；
2. 当前版本 API/协议/数据模型文档；
3. 本目录路线图与架构文档；
4. 根目录总体调研；
5. issue、聊天记录和临时笔记。

发现冲突时不要自行选择“看起来更新”的版本，应先写清冲突并更新文档版本。

## 当前固定决策

- 所有业务服务、网关、协作路由、持久化与微服务治理使用 Java。
- 浏览器使用 TypeScript、Tiptap 和 Yjs。
- `collab-codec-service` 是唯一允许的 TypeScript 服务端组件，只做 Yjs 合并、压缩、物化和校验；它不拥有业务数据和决策权。
- 初期从 `core-service` 模块化单体开始，服务边界被代码和测试证明后再逐个提取。
- `collaboration-service` 是部署单元名称；文档中的 “collaboration node” 仅指它的某个运行实例，不是另一个服务。
- 实时编辑热路径不经过 RocketMQ，也默认不等待 codec service。
- PostgreSQL/operation log 是耐久事实，Elasticsearch 是可重建投影。
- Nacos 从 Day 1 作为 WSL Docker 可选 profile 准备并做一次兼容性验证；只有进入多实例/多服务阶段后才成为业务运行依赖。
- 未经真实测试的性能数字只能写“目标”，不能写进简历成果。

## 状态标签

- `Draft`：方案可讨论，不能据此形成兼容承诺。
- `Accepted`：当前执行基线；变更需要 ADR 或评审记录。
- `Implemented`：代码和自动化测试已经覆盖。
- `Verified`：还经过集成、故障或性能验证。
- `Deprecated`：只为迁移保留，不得新增依赖。

当前所有文档均为 `Draft v0.1`，Phase 0 结束时进行第一次基线评审。
