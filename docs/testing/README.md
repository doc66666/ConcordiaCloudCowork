# 测试记录与开发入口

## 2026-12-11：Agent 渐进记忆、原生图片与云端真实用户验收

[完整固定归档](https://github.com/doc66666/ConcordiaCloudCowork/blob/259dacefd7939eb8f43b102c1891fb407de7732b/docs/testing/results/agent-context-vision-20261211/README.md)位于独立测试分支 `backend/testing-agent-context-vision-20261211`。功能提交 `7dc1ac2`、既有验收脚本提交 `c6a5cb9`、云端用户流程脚本提交 `5727c54` 均追加到 `main`，没有改写旧历史或删除旧测试分支。

归档保留早期确定性测试、随后真实API迭代和失败证据，明确区分各阶段能力；共1188份归档文件的Git blob哈希已按SHA256SUMS核验，截图、原始请求、脱敏公开回答与工具参数单独留在测试分支，不混入主分支产物。

[云端真实用户验收](https://github.com/doc66666/ConcordiaCloudCowork/blob/259dacefd7939eb8f43b102c1891fb407de7732b/docs/testing/results/agent-context-vision-20261211/agent-cloud-real-20261211-release-a/ACCEPTANCE.md)：直接访问部署后的HTTPS页面，两个真实账号、9组场景、9次自然语言任务、33次真实模型请求，含2次历史整理和1次任务中途压缩。覆盖资料阅读与计划上传、原图识别、真实邀请卡片、人工焦点与Agent锁冲突、两端看到保存内容、选择性跨会话接手、删除来源及服务器图片后的原图恢复、Exa搜索和VIEWER禁止写入。没有mock响应或并发压测；3次测试脚本适配失败及修正均保留，未发现新的业务阻断问题。

[部署回执](https://github.com/doc66666/ConcordiaCloudCowork/blob/259dacefd7939eb8f43b102c1891fb407de7732b/docs/testing/results/agent-context-vision-20261211/deployment/receipt.json)记录已发布源码 `c6a5cb9a33429723a0e93a8b13893ac81f2c6a0f` 与公开前端哈希。只更新前端静态资源，保留旧版本回退；未重启不变的后端容器，最终健康检查通过。之后 `main` 的验收脚本、索引与教程变化不改变运行时代码。专用空间23已归档、文件及本机测试历史清理。

实现和复跑方法见[上下文与原图说明](../agent-context-and-web.md)及 `npm run test:agent-cloud-real`。模型配置仍由本机忽略文件提供，密钥、JWT、服务器环境文件和浏览器profile未归档。

## 2026-12-01：Agent 空间读取与远端更新

[固定测试记录、截图和日志](https://github.com/doc66666/ConcordiaCloudCowork/blob/1cad4ab10bf082b6ddd352e27c90f51dc55ef8f9/docs/testing/results/agent-read-2026-12-01/README.md)位于独立分支 `backend/testing-agent-read-20261201`。已部署并实测业务源码为 `a46f0b3`：前端 242 项、相关后端 24 项、本地浏览器 UI 7 个场景、云端双账号真实业务 8 个场景全部通过。覆盖跨空间隔离、无锁批量读取、实时正文、缓存验权、加锁重读和人工编辑冲突。云端仅模型响应采用确定性 SSE 测试替身，业务服务真实；不做压测、不使用付费模型。首次 Feign 缺少 LoadBalancer 的部署回滚记录和修复后的健康状态一并保留，30 份文件的 Git blob 校验和已验证。

用法和实现边界见[空间读取工具](../agent-workspace-reading.md)。以下既有测试历史保持原样。

历史更新（当时的分支状态，不代表首版入口）：2026-10-28，Agent 功能开发在 `agent` 分支，基于原 `backend/development` 历史；原开发分支未改写。[客户端 Agent 验收](agent.md)已完成，原始记录和截图在独立分支 `backend/testing-agent-20261028`，固定证据提交 `28b29a2675a7da3ecc7f69ae10b677eb6974fd2d`。以下早期“日常开发分支”说明保留其时间语境。

2026-10-27：[轻量文件编辑功能验收](file-editing.md)，覆盖五种格式编辑保存、权限、版本冲突和 Office 副本保护。原始报告、日志与截图单独归档到 `backend/testing-file-editing-20261027`，包括失败记录；此次归档不重新测试或压测。

> 整理日期：2026-10-22。当前固定范围的云端对照验收已完成；本文是索引，不是新一轮压测任务。

## 从哪里继续开发（v1.0.0 更新）

- 默认 `main` 已接入完整开发历史，是今后的克隆/部署入口；`v1.0.0` 固定首版源码。
- `agent` 保留功能开发线，旧 `backend/development` / `backend/workspace-foundation` 保留历史角色，不再作为最新入口。
- 所有既有测试分支保留，不删除、不移动历史记录。本地 `backend/testing` 与远端的差异也没有强行同步。
- 分支清单与归档标签见[发行分支规则](../releases/branch-policy.md)。以下早期测试条目的结论、源码和日期保持原意。

## 首版新增归档

[发布验收与历史补档](https://github.com/doc66666/ConcordiaCloudCowork/blob/5300431372da6f2b105f2d15f1239445b25aa5af/docs/testing/results/release-v1-20261201/README.md)，独立分支 `backend/testing-release-v1-20261201`。

- 本轮：前端234项、草稿专项7项、MCP/Skill浏览器11项通过；Java两模块打包（跳过测试运行）、前端/Codec构建、部署配置校验通过。
- 原始失败结果、截图保留；共78份文件另加SHA256SUMS，逐个Git blob校验一致，包含31张截图。
- 另归档11月25日真实模型/扩展记录、11月30日单机部署及Nacos双人/重启记录，保留原日期与8eadfc0等源码范围，不宣称本轮重新执行。
- 本轮无付费模型推理、无并发压测、没有在空白云主机重新安装。详见固定报告。

## 已保留的测试记录

以下链接全部固定到完整提交 SHA，不随分支后续移动。负载记法为「连接数 / 全体合计更新每秒 / 测量秒数」，不是每位用户的发送速率。

| 记录 | 远端分支 / 报告提交 | 结论与用途 |
| --- | --- | --- |
| [客户端 Agent 与文件编辑](https://github.com/doc66666/ConcordiaCloudCowork/blob/28b29a2675a7da3ecc7f69ae10b677eb6974fd2d/docs/testing/results/agent-2026-10-28/README.md) | `backend/testing-agent-20261028` / `28b29a2` | 前端 179 项、Core 27 项、构建及最终 16 组真实功能通过；12 次阶段运行含失败、19 张截图，共 60 份证据逐 Git blob 校验 SHA-256。代码打包 `71ac917`；无压测，阶段旧记录不作为最终代码复测。 |
| [文件编辑与版本化保存](https://github.com/doc66666/ConcordiaCloudCowork/blob/67348c46ad0242c2c68abfa752bea296f7dcc172/docs/testing/results/file-editing-2026-10-27/README.md) | `backend/testing-file-editing-20261027` / `67348c4` | 前端 92 项、Core 11 项、构建及真实功能最终 8 组场景通过；6 次运行含失败记录、26 张截图，共 51 份证据逐 Git blob 校验 SHA-256。代码打包 `2e2d268`，原验证执行于提交前工作区，归档不是新 SHA 复测，无压测。 |
| [前端视觉美化](https://github.com/doc66666/ConcordiaCloudCowork/blob/fb7f322835a4039f066fc6d6b626e3f76bae3086/docs/testing/results/web-visual-2026-10-25/README.md) | `backend/testing-web-visual-20261025` / `fb7f322` | 前端 83 项通过、构建通过；保留桌面/手机检查摘要与 5 张截图，7 份证据逐 Git blob 校验 SHA-256。原验证执行于未提交工作区，打包代码为 `585e67b`；归档不等于新 SHA 复测，无压测。 |
| [编辑工作台与用户体验](https://github.com/doc66666/ConcordiaCloudCowork/blob/21bade36d5593702057bdc2bb7ef4f21c397cdd7/docs/testing/results/web-experience-2026-10-25/README.md) | `backend/testing-web-experience-20261025` / `21bade3` | 第一轮前端 76 项、最终 83 项通过；Java 定向 3 项、Rust 单元 3 项及真实资料接口 8 项通过，Rust PG 契约 1 项跳过。保留双端编辑、光标、邀请、预览、草稿/导航和手机布局验收，12 份证据逐 Git blob 校验 SHA-256。两轮执行于提交前工作区，归档不等于新 SHA 复测；无压测。 |
| [异常恢复通知与群聊卡片](https://github.com/doc66666/ConcordiaCloudCowork/blob/184c151f5c1e70d21016416766a7187d64b7a409/docs/testing/results/recovery-notifications-2026-10-23/README.md) | `backend/testing-recovery-notifications-20261023` / `184c151` | 两人真实链路 14/14、清理错误 0；冷恢复通知、Chat 停机补发、确认丢失/过期租约去重及权限回归。12 份证据已逐 Git blob 校验 SHA-256；Java 定向 7 项、前端 67 项、Rust 单元 3 项通过。归档不是针对新 SHA 重测，无压测。 |
| [普通文件、两人旅程与成员页](https://github.com/doc66666/ConcordiaCloudCowork/blob/27bcc6b7262bb8c99aea83b3e4081cff7bc44a16/docs/testing/results/files-members-2026-10-23/README.md) | `backend/testing-files-members-20261023` / `27bcc6b` | 7 轮成功/失败报告全部保留，45 份证据逐 Git blob 校验 SHA-256；文件最终 11/11、两人链路最终 11/11、前端最终 65 项通过。原测试针对未提交工作树，归档不等于针对新 SHA 重测；无压测。 |
| [2026-10-19 本地基线清单](https://github.com/doc66666/ConcordiaCloudCowork/blob/13dfefd8341e4b8672c83d8515d8344532335b77/tests/reports/2026-10-19/manifest.json) | `backend/testing` / `13dfefd` | 保留双节点初测、调整后测试、单节点对照、codec 传输诊断与进程恢复的 7 份 JSON；仅短时开发基线，包含失败，不是生产容量。 |
| [云端阶段一](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63afc6f12659b089cb49085fd8c665e707a4b/docs/testing/results/cloud-2026-10-20/README.md) | `backend/testing-cloud-concurrency` / `8df63af` | 业务基线 `aa93985`；100/100/600 软亲和与 32/200/600 分散连接有效通过。 |
| [云端阶段二](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63afc6f12659b089cb49085fd8c665e707a4b/docs/testing/results/cloud-2026-10-20-phase2/README.md) | 同上 | 500/35/60 通过；不等于 500 人持续高频编辑。 |
| [云端阶段三](https://github.com/doc66666/ConcordiaCloudCowork/blob/8df63afc6f12659b089cb49085fd8c665e707a4b/docs/testing/results/cloud-2026-10-21-phase3/README.md) | 同上 | 500/50 没有有效容量通过；失败、过载与工具限制原样保留。 |
| [诊断与计时复验](https://github.com/doc66666/ConcordiaCloudCowork/blob/e45887541df39a4efac83423f852a57677cec5ad/docs/testing/results/cloud-revalidation-2026-10-21/README.md) | `backend/testing-cloud-revalidation-20261021` / `e458875` | 16/50/20 通过；100/100/60 虽客户端与 PG 全文一致，仍因驱动调度和延迟失败；后续跳过记录保留。 |
| [原驱动 / 两分片固定对照](https://github.com/doc66666/ConcordiaCloudCowork/blob/94c482c73bc748b37790294736baff56a36440aa/docs/testing/results/cloud-driver-ab-2026-10-21/README.md) | `backend/testing-driver-ab-20261021-082105` / `94c482c` | 两轮 smoke 与四轮 ABBA 全部通过；正式档固定 100/100/60，850 份证据及哈希清单已保留。 |
| [Rust Chat 真实接口与停机恢复](https://github.com/doc66666/ConcordiaCloudCowork/blob/ed3352020d1fd8f31e43e596dda1c3b10d093203/docs/testing/results/chat-real-e2e-2026-10-22/README.md) | `backend/testing-chat-e2e-20261022` / `ed33520` | 冻结 `d928046`：11/11 场景通过，71 次应用请求 + Apifox 4 用例/8 断言。真实 Core/Rust/PG/Redis，无浏览器/压测；保留首次工具失败与后续成功证据。 |

最新对照的开发基线是 `5da10f7633474c46309c364e781473cc3672b0bd`，冻结实测提交是 `79c226c2210b3674c8d6c00898bc1dfe10eb3e6d`，最终报告提交是 `94c482c73bc748b37790294736baff56a36440aa`。三者用途不同，不能把报告提交日期当作重新测试日期。最新测试分支相对该开发基线没有生产业务代码差异。

本轮已满足固定验收范围，后续可以回到功能开发，不必继续重复同档压测。最新正式轮次的应用 P95 为 17.99–22.10 ms、P99 为 24.13–36.96 ms；全部为同机回环、单文档软亲和落在同一节点，Core 鉴权为测试替身，不是浏览器、Nacos/MQ 全栈或多物理机容量。最新结果没有复现旧失败，但不推翻旧记录，也不能确定旧失败的唯一原因。长期内存平台、500 人高频编辑和真实全栈性能仍未证明。

## 固定归档标签

除原分支外，以下附注标签固定各批次最终报告提交；标签是归档定位点，不是生产发布版本，也不替代测试分支。后续不移动或覆盖它们。

| 标签 | 对应完整提交 |
| --- | --- |
| `archive/tests/baseline-2026-10-19` | `13dfefd8341e4b8672c83d8515d8344532335b77` |
| `archive/tests/cloud-concurrency-2026-10-21` | `8df63afc6f12659b089cb49085fd8c665e707a4b` |
| `archive/tests/cloud-revalidation-2026-10-21` | `e45887541df39a4efac83423f852a57677cec5ad` |
| `archive/tests/cloud-driver-ab-2026-10-21` | `94c482c73bc748b37790294736baff56a36440aa` |

2026-10-22 整理核对：四个报告目录分别含 7、8627、891、853 个 Git 文件；最后一组包含 850 份 evidence 文件及报告、属性文件、校验清单。本次直接读取 Git blob，对最新批次全部 850 份 evidence 逐项执行 SHA-256 校验，覆盖数量与清单一致，全部匹配。其余批次确认固定提交、目录与文件仍可读取，未宣称为它们补做原始哈希校验。

这里的“保留”指已经提交到 Git 的报告、工具、日志与证据；不包括原本未提交的云机数据库目录、缓存或临时故障现场。没有删除旧分支、日志或失败报告，没有复制数据库到仓库，没有 squash、rebase 或 force push。

## 工具放在哪里

- 聊天的[有界真实联调脚本](../../backend/services/chat-service/scripts/real-e2e.mjs)和[运行说明](chat-real-e2e.md)保留在开发分支；实际启动 Core/Rust/PG/Redis 验证功能及故障，不是压测。2026-10-22 结果独立保留在 `backend/testing-chat-e2e-20261022`，没有合并或移动旧云端结果。
- 开发分支已有[统一验收器](../../backend/services/yjs-codec/scripts/cloud-acceptance.mjs)、[报告检查入口](../../backend/services/yjs-codec/scripts/check-cloud-result.mjs)、[对照计划与离线汇总](../../backend/services/yjs-codec/scripts/cloud-driver-comparison.mjs)和[两分片工具说明](../../backend/services/yjs-codec/scripts/sharded/README.md)。后续开发可直接维护，不需要合并整批云端日志。
- 云端六份 Python 监督/生命周期/冻结工具留在[最新归档提交的 scripts 目录](https://github.com/doc66666/ConcordiaCloudCowork/tree/94c482c73bc748b37790294736baff56a36440aa/backend/services/yjs-codec/scripts)。它们依赖 Linux、专用 `repo/`、`tools/` 布局和隔离依赖，不作为 Windows 日常启动入口。本次不复制、改写或执行。
- [云端交接文档](cloud-concurrency-handoff.md)改为已完成的执行记录，保留原始六轮流程以便复现；不是下一次任务的自动授权。未来确需测试时重新明确场景、资源预算和停止条件，再从最新开发代码建立独立测试分支。

## 后续提交约定

业务代码、通用测试工具与原始测试结果分开提交；结果继续放独立测试分支。每次测试记录开发基线、冻结实测 SHA、实际环境/参数、失败和跳过、原始退出码、一致性与清理证据，最后用普通提交和推送保存。可复用工具经检查后单独移入开发分支，并注明来源；不把测试分支整体合并当作“更新开发代码”。

此前归档整理没有启动 WSL、Docker、服务或发压器；后续聊天联调按明确任务独立执行，不意味着自动安排下一轮压测。
