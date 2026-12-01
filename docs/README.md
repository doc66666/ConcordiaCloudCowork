# 技术文档入口

**当前发行版 v1.0.0，默认入口 main。** 早期路线图和日期记录保留学习过程；与当前实现冲突时，以该发行版源码、服务说明和下面的功能文档为准。历史报告只证明各自注明的源码与环境。

## 配置与部署

- [完整单机部署](../deploy/compose/small-server/README.md)：构建、初始化、Nacos/MQ、HTTPS、资源预算、备份和升级。
- [分支与发行约定](releases/branch-policy.md)、[发行变化](../CHANGELOG.md)、[测试记录与固定证据](testing/README.md)。
- [Windows / IDEA / WSL 起步](10-day-1-bootstrap.md)：早期教学，不是今天的完整安装手册。

## 按功能阅读

| 想理解什么 | 入口 |
| --- | --- |
| 服务边界与数据流 | [总体架构](03-architecture.md)、[数据模型](04-data-model.md) |
| 登录、权限与接口约定 | [REST 约定](05-api-conventions.md)、[认证 API](api/openapi-implemented-auth-v0.1.yaml) |
| WS、票据、共享日志、持久化、降级 | [实时协议](06-realtime-protocol.md)、[Collaboration](../backend/services/collaboration-service/README.md) |
| Yjs 算法适配 | [Codec](../backend/services/yjs-codec) |
| 聊天与邀请卡片 | [Rust Chat](../backend/services/chat-service/README.md) |
| 上传下载和删除清理 | [普通文件](../backend/services/core-service/FILES.md) |
| Office / 文本编辑保存 | [文件编辑](file-editing.md)、[前端工作台](../frontend/web/README.md) |
| Agent 调用与业务操作 | [LangGraph 状态图](agent-state-graph.md)、[工具](agent-business-tools.md)、[文件租约](agent-file-editing.md) |
| 选定空间、快速读正文与编辑前重读 | [空间读取工具](agent-workspace-reading.md) |
| Agent 多会话与原文引用 | [IndexedDB 记忆系统](agent-memory.md) |
| 通用工具与自定义能力 | [MCP / OAuth / stdio / Skills](agent-extensions.md) |

## 已固定的架构决策

- Core、Collaboration 使用 Java，Codec 使用 TS 官方 Yjs，Chat 使用 Rust；用户端 Agent 不增加模型调用服务器。
- Java 注册发现使用 Nacos + OpenFeign；网关尚未引入，内部凭据与用户 JWT 分开。
- 文档软亲和用于新连接；跨节点 Redis 日志、提示唤醒和轮询兜底一直保留，不是严格单主。
- 热路径不逐条写 SQL；Redis 接收 ACK 与 PG 耐久 ACK 分开，批量增量归档和快照合并分开。
- 文件整包保存与 Yjs 协作不同；角色/租约/版本检查仍由后端执行，Agent 不能绕过。
- 没有部署 Elasticsearch、Redis Cluster 或数据库高可用；早期规划提及这些不表示已经实现。
- 性能结论严格引用[对应测试环境和范围](testing/README.md)，不把连接数当作同时高频编辑人数。

## 历史学习材料

[项目章程](00-project-charter.md)、[路线图](01-roadmap.md)、[拆分演进](02-microservice-evolution.md)、[开发流程](07-development-workflow.md)、[起步计划](08-phase-0-phase-1-playbook.md)、[学习计划](09-learning-and-review-plan.md)。这些文件中的“当前阶段”“尚未实现”可能描述当时状态，不能替代 v1.0.0 功能列表。
