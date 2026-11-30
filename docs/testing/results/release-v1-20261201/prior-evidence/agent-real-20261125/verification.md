# Agent 真实模型封版验收

2026-11-25（Asia/Shanghai）。结果：通过，7 项场景，18 次真实模型请求，浏览器错误 0。

## 验证结果

1. 浏览器正常注册、登录、创建协作空间，接入本机标准 MCP 模板服务。
2. 第一会话记录原始项目约定，第二会话由模型自主读取并选择原文引用，保留来源。
3. 模型实际调用 MCP 模板工具，使用只有服务返回结果中才存在的模板编号创建验收说明.md；从后端重新下载确认编号、来源代号、负责人及失败处理原文齐全。
4. 模型获取锁、下载文件、在浏览器修改正文并上传回同一文件。上传前查 PostgreSQL 活动 AGENT 租约为 1，竞争的 HUMAN 编辑请求返回 409。保存后文件 ID 不变，版本 0→1，正文仅将待复核替换为已验收，活动租约为 0。
5. 模型编写并安装 final-review Skill，并在同一任务内调用 load_skill。
6. 刷新后 Skill 原文、版本和历史引用保留；API Key 清空。重新配置模型后，新会话实际读取此前安装的 Skill，没有重复安装。
7. 真实模型流式输出可见后点击停止；保留部分回答，任务状态为 cancelled，不再新增模型请求。

本次没有发现需要修改产品代码的功能问题。只增加了可重复运行的封版验收脚本和说明。

## 证据

- report.json：逐项结果、实际模型工具调用、业务请求方法/路径、锁验证、文件校验值和清理状态。
- created-document.md / saved-document.md：从真实 Core/S3 下载的修改前后正文。
- cross-session.json / persisted-evidence.json：原始历史、来源和引用快照。
- installed-SKILL.md：模型实际编写并安装的技能原文。
- 01～06 PNG：真实浏览器截图，已检查无凭据展示。
- manifest.json：基准提交及未提交工作区文件 SHA-256，另含实际运行 Core JAR 校验值。

## 环境与范围

真实模型、Chromium、LangGraph、IndexedDB、Core、PostgreSQL、Redis、RustFS S3；MCP 是用户本机运行的标准模板服务，没有伪造模型/业务响应。仅使用合成账号和独立数据。未覆盖所有第三方 MCP 的可选协议扩展，未进行负载测试。

总共 18 次模型 HTTP 请求。未索取 usage 流字段，报告不推算 token 数或费用。配置密钥位于 Git 忽略的私密文件，未写入归档。

本轮临时数据库、Redis、S3 容器及数据卷全部清理，Core/Vite/浏览器/MCP 进程退出。已有用户数据没有更改。

## 复跑

在 frontend/web 运行 npm run test:agent-final-real。依赖已有 WSL Docker、PostgreSQL 容器、已构建 Core JAR，以及 .secrets/agent-test.json 中的模型配置。可通过 AGENT_TEST_CONFIG、AGENT_JAVA、AGENT_WSL_DISTRO、AGENT_PG_CONTAINER、PLAYWRIGHT_MODULE、AGENT_CHROMIUM 指定环境。脚本设 32 次模型请求上限，使用独立 ccw_final_* 数据并在 finally 清理。

记录留在 Git 忽略目录，尚未推送；后续仍归档到独立测试分支。
