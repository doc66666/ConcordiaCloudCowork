# 通用 MCP / 自定义 Skill 验收

日期：2026-11-25（Asia/Shanghai）。测试对应工作区版本，文件哈希见 manifest.json；尚未提交/推送。

- Agent 单元与组件测试：13 文件、120 项通过。
- TypeScript + Vite 构建通过，仍有原有大分包提示。
- 新增浏览器套件：11 项通过，详见 report.json；本机模型 SSE 请求 36 次，无付费调用。
- 原有 UI：7 项通过，含流式响应、取消、窄屏。
- 原有记忆系统：5 项通过，含原文引用、刷新、压缩保留、同会话多标签锁。
- 没有压测，未启动 Java/数据库等产品服务；模型与 Core 为测试桩。浏览器、LangGraph、IndexedDB、MCP SDK、HTTP/SSE/OAuth 以及 stdio 子进程为真实执行。

## 实际修复

授权完成后原 transport 已启动，不能重复 connect：保留 OAuth provider 状态并重建 client/transport。
图片输入单独计算体积，避免错误套用文本上下文预算；图片原始 base64 不重复保存进工具文本。
切换会话清空本轮附件，避免旧附件出现在新会话。
本机桥接准确声明其转发的 capabilities，断开后移除上游连接缓存。
Skill 修改带版本检查与账号/取消检查，原文及 ZIP 参考文件持久化。

## 截图

本轮成功截图清单见 report.json。目录内 failure.png 是此前排查 OAuth 时的失败现场，保留作过程记录，不是当前结果。

## 边界

验证标准工具调用、资源/提示词及静态认证/PKCE，不代表已适配所有第三方 MCP 的可选客户端能力（sampling/elicitation/roots 等）。未使用真实付费模型验证自主规划成功率。第三方命令仍由用户在本机配置，网页不能直接启动进程。

结果留在 Git 忽略目录；后续按用户既有约定将记录/截图归档到独立测试分支。
