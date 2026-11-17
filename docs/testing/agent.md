# 客户端 Agent 功能验收与复跑

Agent 聊天面板已支持历史问答、流式 Markdown、底部输入框、折叠配置与工具详情；跨会话引用保留原文和来源。见[界面说明与复跑](agent-ui-functional.md)。本轮完整[测试记录与截图](https://github.com/doc66666/ConcordiaCloudCowork/blob/9e40714d7e42319c170b4a1fb6cc9074c03d5593/docs/testing/results/agent-ui-2026-11-17/README.md)单独保存在 `backend/testing-agent-ui-20261117`，下列旧归档继续保留。

2026-11-17 真实跨会话验收：完整应用 UI 注册、登录、创建空间 → 真实 Core/PostgreSQL/Redis → 真实 `deepseek-flash` → 两项历史工具与 IndexedDB。6 组检查全部通过；5 次用户任务共 8 次模型请求，包含一次真实压缩。相关原文准确引用、无关消息未选入，刷新后继续回答不重读来源，压缩后仍保留原文与来源。未改业务代码，未压测，专用资源已清理。复跑：`npm run test:agent-memory-real`；[真实验收记录与截图](https://github.com/doc66666/ConcordiaCloudCowork/blob/ff0e8d1091548b1537424d258cdc77f7547f7739/docs/testing/results/agent-memory-real-2026-11-17/README.md)。以下早期模拟测试及其分支保持原样。

2026-11-17 记忆增量：多会话、IndexedDB、两项历史工具、原文引用及压缩去留已接通。8 个 Agent 测试文件 102 项通过，真实浏览器 5 个功能场景通过，TypeScript/生产构建通过。模型使用确定性 SSE fixture，无真实供应商调用、无压测；复跑脚本与范围见[记忆实现与验收](../agent-memory.md)。报告、构建日志与截图单独归档在 [backend/testing-agent-memory-20261117](https://github.com/doc66666/ConcordiaCloudCowork/blob/fb7dc2420df9442ee4f5a66eda8f586ae387250c/docs/testing/results/agent-memory-2026-11-17/README.md)，保留旧测试分支。

2026-11-17 增量验证：显式 LangGraph 状态图迁移完成，5 个 Agent 测试文件 83 项通过，TypeScript 与生产构建通过。使用模拟 SSE 模型和业务接口替身，未重跑真实供应商/完整后端旅程，不压测；细节与定向复跑见[状态图说明](../agent-state-graph.md)。下文归档属于 2026-10-28 版本。

日期：2026-10-28。开发分支 `agent`，测试证据单独保存在 `backend/testing-agent-20261028`。继承原开发历史，不覆盖旧测试分支，不压测。

固定归档入口：[测试记录与截图](https://github.com/doc66666/ConcordiaCloudCowork/blob/28b29a2675a7da3ecc7f69ae10b677eb6974fd2d/docs/testing/results/agent-2026-10-28/README.md)。60 份 evidence 文件均按提交后的 Git blob 核对 SHA-256，一致；其中 19 张截图，包含阶段失败记录。

代码提交：`eaef895`（文件租约与后端保护）、`71ac917`（客户端 Agent、业务工具、Office 与完整文件改写、焦点许可和测试脚本）。验证执行于这些提交打包前的工作区；文档和归档提交不是新一轮测试。

## 最终结果

- 前端 24 个测试文件，179 项通过。TypeScript 与生产构建通过（保留依赖分块体积提醒）。
- Core 27 项通过：FileEditLeaseServiceTest 11、DocumentFileLeaseGuardTest 2、FileServiceTest 14。
- 最终真实旅程 `ccw_agentfile_330a37314c81`：16 组全部通过，使用隔离 PG、Redis、S3、Core、浏览器及真实模型，没有清理失败。
- 前阶段只读 Agent 3 组、人工文件编辑 8 组与其他 Agent 阶段成功/失败记录一并归档，不冒充它们针对最终代码重新执行。

真实模型接收自然语言任务后，实际完成 MD 全文改写、DOCX 基础正文修改、XLSX 单元格更新。确认原文件 ID 不变、rowVersion 增加、其他账号下载内容正确、原件备份一致、本地 Office Blob 与下载字节一致、保存后锁释放。TXT/CSV 也走真实接口改写保存。

同时覆盖注册身份、只读权限拒绝、有人编辑时拒绝取锁、同文件争锁、旧令牌/过期保护、树操作保护、版本冲突、取消与失锁保留草稿、创建空间/目录/文档、邀请接受和移动/重命名。

本轮新增单元回归：不确定上传后中止整个模型循环，不继续创建空间；CSV 格式错误不上传、修正后可保存；文本备份与草稿保留 BOM/CRLF。初次构建在测试代码使用 findLast 与当前 TS lib 不匹配处失败，已改用 reverse().find()，保留首次失败与修复后的构建日志。

## 如何复跑

JDK 21、Maven、Node >=22.12、现有 WSL Docker PG、Redis/RustFS 镜像及 Playwright/Edge 是前提。沿用项目已有本地凭据配置。模型测试配置保存在 Git 忽略的 `.secrets/agent-test.json`：baseUrl、model、apiKey；使用自己的配置，不能提交真实密钥。

```powershell
mvn -pl backend/services/core-service '-Dtest=FileEditLeaseServiceTest,DocumentFileLeaseGuardTest,FileServiceTest' test
mvn -pl backend/services/core-service -DskipTests package
cd frontend/web
npm ci
npm test -- --maxWorkers=2
npm run build
$env:PLAYWRIGHT_MODULE='C:/path/to/playwright'
npm run test:agent-files
```

脚本默认 WSL `FedoraLinux-43` 的 root，PG 容器 `concordia-cloud-cowork-local-postgres-1`（15432）；专用测试端口 18088/15175/16386/19003。支持 AGENT_JAVA、AGENT_WSL_DISTRO、AGENT_PG_CONTAINER、AGENT_TEST_CONFIG 覆盖。先检查端口，不结束其他用户进程；创建独立随机数据库、容器和存储卷，finally 清理。

## 验证边界

没有压力测试、生产容量承诺或 Office 无损兼容认证。DOCX 不保留复杂排版；XLSX 不计算公式；Yjs DOCUMENT 不走普通附件覆盖。邀请验证至记录创建、受邀人接受和访问权限；本旅程关闭聊天投递，未重测实际卡片送达。模型运行有次数、时限和文件大小预算；结果受模型服务可用性影响。

原始运行报告、日志、截图和 SHA-256 清单在测试分支的 `docs/testing/results/agent-2026-10-28/`，业务分支只保留源码、可复跑测试和本说明。使用与实现：[业务工具与完整编辑流程](../agent-business-tools.md)、[租约实现](../agent-file-editing.md)。
