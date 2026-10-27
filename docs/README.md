# ConcordiaCloudCowork 开发文档索引

> 状态：执行基线；2026-10-22 完成测试记录与开发入口整理
>
> 当前阶段：软亲和路线固定范围云端对照已通过，继续功能开发
>
> 更新规则：代码、接口和数据结构发生变化时，同一提交必须更新对应文档

当前正式设计请先读 [总体架构](03-architecture.md)，具体升级与配置看 [collaboration-service README](../backend/services/collaboration-service/README.md)。早期调研中的严格 Single Writer、owner epoch 和逐更新 SQL 写入等设想已经被本次决策替代，不再是当前开发要求。历史路线图与启动教学保留供回顾。

继续开发使用 `backend/development`。所有已提交的成功、失败与跳过记录统一从[测试记录索引](testing/README.md)进入，保留原测试分支并用归档标签固定提交。[云端交接文档](testing/cloud-concurrency-handoff.md)现为已完成任务的历史执行说明，不是新任务；当前不追加压测。聊天阶段仅进行本地有界功能测试，没有重跑协作压力场景。

聊天最小实现已加入：Rust HTTP 服务、文本私聊、空间群聊、邀请卡片与可靠投递，见 [Chat Service 启动与接口说明](../backend/services/chat-service/README.md)。原 [Rust 聊天调研计划](rust-chat-plan.md) 保留作方案背景；WS 推送、多节点部署、未读回执未实现。未重写 Java 协作链路，未启动新一轮压测。

聊天真实接口联调已完成：实际 Core JWT、Rust、Redis、PostgreSQL 共 11 个场景通过，包含停机恢复和现有 Apifox 回归；没有操作浏览器。复跑入口与未验证范围见[聊天联调说明](testing/chat-real-e2e.md)，结果单独归档到测试分支。

2026-10-23 普通文件基础功能已接入：上传、下载、当前权限、文件树与异步删除清理；真实接口 11 个场景通过，无压测。数据流、启动与测试边界集中在 [Core FILES.md](../backend/services/core-service/FILES.md)。

同日补齐前端注册入口并增加[两人全链路功能验收](testing/two-user-journey.md)，连接真实登录、邀请、聊天、Yjs、归档、附件和 MQ 撤权；不重跑压测。前端是纯文本 Y.Text，不是完整富文本产品。

## 建议阅读顺序

2026-10-27 新增 [轻量文件编辑与保存](file-editing.md)：MD/TXT、CSV/XLSX、基础 DOCX 编辑器共用版本化文件保存接口；包含格式边界、Office 副本策略和功能验收入口。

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

- 已实现的 Core、实时协作、协作路由和正文持久化继续使用 Java；新增 Chat 主体按用户 2026-10-22 的决定采用 Rust，实施方案见上述计划。
- 浏览器使用 TypeScript、React、CodeMirror 和 Yjs；上传的 DOCX 附件另有 Tiptap 基础编辑器，采用整文件保存，不参与 Yjs 实时富文本协作。
- `yjs-codec` 是 TypeScript 服务端组件，只做 Yjs 合并、压缩、物化和校验；它不拥有业务数据和决策权。新增 Rust Chat 不改变这项边界。
- 初期从 `core-service` 模块化单体开始，服务边界被代码和测试证明后再逐个提取。
- `collaboration-service` 是部署单元名称；文档中的 “collaboration node” 仅指它的某个运行实例，不是另一个服务。
- 实时编辑热路径不经过 RocketMQ 或 SQL；当前仍通过 codec 验证每条新更新，不能宣称完全不依赖 codec。
- 新连接默认文档软亲和，跨节点共享日志与轮询兜底始终保留；不要求所有同文档连接必须在同一台机器。
- Redis 接收确认与 PostgreSQL 耐久确认分开；增量落库与周期快照合并分开。
- PostgreSQL/operation log 是耐久事实，Elasticsearch 是可重建投影。
- Nacos 从 Day 1 作为 WSL Docker 可选 profile 准备并做一次兼容性验证；只有进入多实例/多服务阶段后才成为业务运行依赖。
- 未经真实测试的性能数字只能写“目标”，不能写进简历成果。

## 状态标签

- `Draft`：方案可讨论，不能据此形成兼容承诺。
- `Accepted`：当前执行基线；变更需要 ADR 或评审记录。
- `Implemented`：代码和自动化测试已经覆盖。
- `Verified`：还经过集成、故障或性能验证。
- `Deprecated`：只为迁移保留，不得新增依赖。

总体架构为 Accepted 决策；具体场景按[测试记录索引](testing/README.md)中的源码版本与报告标记 Verified。最新六轮对照通过不代表整个生产系统、所有负载档位或长期稳定性已经验收；历史报告只证明各自注明的源码版本。
