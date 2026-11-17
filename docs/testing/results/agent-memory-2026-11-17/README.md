# Agent 状态图与记忆系统：功能测试归档

日期：2026-11-17。测试分支：`backend/testing-agent-memory-20261117`。从本次记忆系统代码提交派生，仅新增本目录；旧代码提交与其他测试分支保留。

## 对应代码

- 原开发分支起点：`510b8f022a59f22b5c1658b5a893d2a1ba076a5b`。
- [显式 LangGraph 状态图](https://github.com/doc66666/ConcordiaCloudCowork/commit/85469099697e04893f5908299e784ad55703b2da)：模型、工具、结束三个节点，串行写入与预算，协议错误、取消及清理。
- [客户端会话与记忆](https://github.com/doc66666/ConcordiaCloudCowork/commit/f6bd11954a2a1d3c5cea600f48670ef886aaa918)：IndexedDB、多会话、两项历史工具、原文快照和来源、模型决定引用去留、跨标签页互斥。
- [实现与复跑说明](https://github.com/doc66666/ConcordiaCloudCowork/blob/f6bd11954a2a1d3c5cea600f48670ef886aaa918/docs/agent-memory.md)。

## 结果与证据

| 验证 | 结果 | 原始记录 |
|---|---|---|
| 第一份独立代码提交 | 5 个文件 / 83 项 Agent 测试通过 | [状态图测试日志](evidence/graph-tests.log) |
| 第一份代码构建 | TypeScript 与 Vite 构建通过 | [状态图构建日志](evidence/graph-build.log) |
| 完整记忆系统 | 8 个文件 / 102 项 Agent 测试通过 | [记忆系统测试日志](evidence/memory-tests.log) |
| 完整代码构建 | TypeScript 与 Vite 构建通过 | [记忆系统构建日志](evidence/memory-build.log) |
| 原生浏览器功能验证 | 5 个场景通过 | [结构化报告](evidence/report.json)、[当时的验证说明](evidence/verification.md) |
| 引用界面 | 来源、消息 ID、原文与保留状态可见 | [截图](evidence/session-reference.png) |

构建保留大依赖分块警告。浏览器场景覆盖来源会话持久化、第二会话实际读取并选择原文、刷新恢复但不恢复密钥、压缩移出引用却保留快照，以及跨标签页同会话互斥。

图版本的测试和构建在独立索引快照上执行，通过后形成第一份提交；完整版本在当前工作区补录日志后形成第二份提交。浏览器报告与截图沿用实现阶段已通过的记录，本次归档没有再次操作页面，也没有把归档时间写成新的浏览器测试时间。

## 保留的失败记录

[首次验证路径失败](evidence/graph-tests-initial-path-failed.log)：临时快照最初位于 .git 目录，Vite/jsdom 无法解析面板测试路径，4 个文件的 72 项测试通过、1 个测试文件未加载。随后将相同索引快照放到系统临时目录，未改变代码，83 项通过。此记录用于说明环境问题，不冒充业务缺陷或成功验收。

## 验证边界与完整性

- 真实 React、LangGraph、IndexedDB 和 Web Locks；模型端为确定性 OpenAI 兼容 SSE fixture。
- 未调用真实模型供应商，未重跑完整后端业务旅程，未做压测；不证明模型的自主筛选质量或线上容量。
- 测试源码与复跑脚本保存在功能分支，生成日志、报告和截图只保存在本测试分支。
- [metadata.json](metadata.json) 记录代码提交与 tree；[SHA256SUMS.json](SHA256SUMS.json) 对除清单自身外的归档文件记录 Git blob 字节 SHA-256。证据文件禁用换行转换，保留原始字节。
