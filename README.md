# ConcordiaCloudCowork

一个可自部署的协作工作台：空间与成员管理、实时文档、文件编辑、聊天邀请，以及运行在用户浏览器中的 Agent。

**首个公开发行版：v1.0.0 · MIT · 默认分支：main**

以 Java 微服务、分布式协作和客户端 Agent 为重点的学习与工程实践项目。包含源码、配置模板、构建脚本和功能验收记录；单机演示及有限压测不等于生产高可用承诺。

## 功能

- **协作空间**：注册登录、成员角色、邀请卡片、文件树、移动/重命名/删除、版本冲突检测。
- **实时文档**：CodeMirror 多标签编辑、Yjs 增量同步、多人光标、跨节点广播、离线草稿与重连恢复、后台增量持久化和快照。
- **普通文件**：上传下载，MD/TXT/CSV/XLSX/基础 DOCX 编辑保存，图片/PDF/表格预览；人工编辑与 Agent 共享文件租约。
- **聊天**：Rust 私聊、空间群聊、邀请/恢复通知卡片、可靠投递和去重。
- **客户端 Agent**：LangGraph 状态图、OpenAI 兼容模型、流式输出/取消、业务工具、IndexedDB 多会话、带原文来源的跨会话引用、MCP HTTP/SSE/OAuth、本机 stdio 桥接和自定义 Skills。
- **空间内读取**：Agent 先选择工作空间，可批量查目录和只读正文（含实时文档）；缓存仍验权、验版本，编辑前重新加锁并重读。见[读取工具说明](docs/agent-workspace-reading.md)。

## 架构

```mermaid
flowchart LR
  UI[浏览器 React / Yjs / LangGraph] --> HTTPS[HTTPS 入口]
  UI --> Model[用户配置的模型 / MCP 服务]
  HTTPS --> Core[Java Core]
  HTTPS --> Collab[Java Netty Collaboration]
  HTTPS --> Chat[Rust Chat]
  Core -. 注册 .-> Nacos[Nacos]
  Collab -. 发现 Core / OpenFeign .-> Nacos
  Core --> Redis[Redis 缓存 / 租约 / 共享增量日志]
  Collab --> Redis
  Core --> PG[PostgreSQL 三个逻辑数据库]
  Collab --> PG
  Chat --> PG
  Core --> S3[私有 S3 / MinIO 文件]
  Core --> MQ[Outbox + RocketMQ]
  MQ --> Collab
  Collab --> Codec[TypeScript Yjs Codec]
```

Core 管身份、空间、权限和普通文件；Collaboration 管连接、协作同步及持久化；Codec 调用官方 Yjs 算法；Chat 保存消息。Java 服务使用 Nacos/OpenFeign，Rust/TS 内部调用使用配置的 HTTP 地址。没有 Spring Gateway，HTTPS 反向代理也不代替各服务的业务授权。

新连接按文档软亲和选路，仍保留跨节点共享日志与轮询兜底。实时更新接收路径不逐条写 SQL；Redis 接收确认、PostgreSQL 耐久确认分开，后台批量归档并生成快照。

## 开始使用

1. **部署完整系统**：[单机部署教程](deploy/compose/small-server/README.md)。保留 Nacos、RocketMQ、Redis、S3 与三个逻辑数据库，包含密钥生成、顺序启动、HTTPS、备份和升级。
2. **理解实现**：[文档入口](docs/README.md) → [总体架构](docs/03-architecture.md) → [实时服务](backend/services/collaboration-service/README.md) → [Agent 状态图](docs/agent-state-graph.md)。
3. **核对证据**：[发行说明](CHANGELOG.md)、[测试记录](docs/testing/README.md)、[分支规则](docs/releases/branch-policy.md)。

```bash
git clone https://github.com/doc66666/ConcordiaCloudCowork.git
cd ConcordiaCloudCowork
git switch main
# 稳定复现本次发行版：git switch --detach v1.0.0
```

构建需要 Java 21、Node 22.12+ 和 Rust；部署教程提供 Docker 构建方式，不必手动配置编译器。Windows 开发可使用 IDEA + WSL Docker；早期[起步教学](docs/10-day-1-bootstrap.md)是学习记录，完整发行版配置以新部署教程为准。

## 能力边界

- 实时 Yjs 文档与上传文件是两种数据。DOCX/XLSX 采用整文件保存，不是完整的多人 Office 编辑；不保证复杂格式、宏、批注、图表无损，不计算 Excel 公式。见[文件编辑范围](docs/file-editing.md)。
- Chat 使用有界 HTTP 轮询；未实现聊天 WS、已读回执或聊天集群验收。
- Agent 历史在当前浏览器 IndexedDB，不能自动跨设备共享；模型 Key 不随历史保存。模型和远程 MCP 需允许浏览器跨域，stdio 需要用户本机桥接；第三方工具行为由其服务实现，接入前应了解权限。见[MCP/Skill 边界](docs/agent-extensions.md)。
- 单机部署没有 Redis Sentinel/Cluster、数据库主从或自动容灾。历史压测有明确负载与测试替身范围，不能推广为“500 人高频编辑已通过”。
- 首版为**源码发行**，GitHub 自动提供源码压缩包；自行构建的产物携带源码 SHA 与校验清单。运行凭据不进入仓库。

## 目录

| 路径 | 内容 |
| --- | --- |
| `backend/services/core-service` | Java 身份、空间、文件、Outbox |
| `backend/services/collaboration-service` | Java Netty 协作 |
| `backend/services/yjs-codec` | TS Yjs 合并与验证 |
| `backend/services/chat-service` | Rust 聊天 |
| `frontend/web` | React 编辑器与客户端 Agent |
| `deploy/compose/small-server` | 完整单机部署 |
| `deploy/compose/local` | 本地开发基础设施 |
| `docs` | 技术说明、接口和测试索引 |

遵循 [MIT License](LICENSE)；第三方依赖和独立部署的软件遵循各自许可证。贡献前请读 [CONTRIBUTING](CONTRIBUTING.md)。
