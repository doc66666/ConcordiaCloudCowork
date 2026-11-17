# Agent 聊天面板功能验收

2026-11-17：右侧聊天布局、Markdown、底部输入框与跨会话引用的浏览器验收。

## 本轮变化

- 顶部保留会话选择与新建；模型配置、会话资料、引用来源与工具详情默认折叠。
- 中间直接展示 IndexedDB 中的历史问答与当前流式回复。停止、失败或意外中断都有标记。
- 回复支持标题、段落、列表、引用、链接与代码块；不执行模型输出的 HTML，不自动加载远程图片。复用已有 `react-markdown`，没有新增运行依赖。
- 底部输入框和发送/停止按钮保持可见；Ctrl/Command + Enter 发送，普通 Enter 换行，中文输入法组合期间不触发发送。
- 自动跟随最新消息；用户上翻时停止自动滚动，可点击“回到最新消息”。失败保留历史，并将问题放回输入框供修改。
- 流式临时消息按实际 `turnId` 交接给保存记录，避免重复展示，也不通过相同问题文本猜测是哪一轮。
- 原文引用、来源、压缩保留策略及账号/空间隔离延续原实现。没有修改业务接口、文件锁或模型授权。

## 测试范围与结果

本轮未压测，也没有重复调用收费模型。浏览器使用实际 React 应用、LangGraph、IndexedDB 和 Web Locks；业务接口使用合成数据，模型内容由本地 HTTP SSE 服务提供。这验证的是界面、实际流式传输与客户端工具链，不能据此宣称完成了新一轮真实模型/后端联调。

- Agent 自动化检查：9 个测试文件，104 项通过。
- 前端构建通过；仍有现有大型依赖包的 chunk 大小提示。
- 新界面浏览器检查：7 组通过，浏览器未捕获未处理异常。
  1. 空会话、默认折叠、底部输入框可见。
  2. 两个会话之间实际调用读取/选择历史工具；原文与来源保持一致，Markdown 正确渲染。
  3. 服务端暂停 SSE 后，浏览器已显示第一段；新片段到达不会打断上翻阅读。
  4. 停止会断开流式 HTTP 连接；部分回复保留且不会重复显示。
  5. 刷新与切换会话恢复历史、引用与停止状态，密钥不被恢复。
  6. 模型 503 错误保留已有聊天记录，并恢复问题输入。
  7. 390 × 844 窄屏可输入、用快捷键发送；1024 × 600 短屏仍有聊天阅读区域。
- 原有跨会话记忆浏览器回归：5 组通过，包括压缩引用去留与另一标签页的会话执行互斥。

## 重跑

在 `frontend/web` 执行：

```powershell
npm test -- --maxWorkers=2 src/agent
npm run build
npm run test:agent-ui
npm run test:agent-memory
```

浏览器脚本需要 Playwright。若不在当前项目安装，可通过 `PLAYWRIGHT_MODULE` 指向已有模块，通过 `AGENT_CHROMIUM` 指向已有 Chromium 可执行文件。脚本会启动并清理自己的 Vite/SSE/浏览器进程，不启动数据库和其他微服务。

输出位于 `frontend/web/test-results/agent-ui-browser/`：`report.json` 与截图；记忆回归输出位于 `frontend/web/test-results/agent-memory-browser/`。这些目录受 Git 忽略，后续归档时遵守项目惯例单独放测试分支。

截图中的旧粉色方框来自 Playwright 默认密钥遮罩：隐藏输入框也参与了遮罩定位。新截图只对可见的密钥输入框遮罩，并使用中性色；配置折叠后不再遮挡无关区域。未修改历史测试归档。


## 固定归档与来源

- 开发代码基线：`a3bbfeda65a3b4b80520b1056440527959895836`（含界面提交 `bb11905` 与浏览器脚本提交 `a3bbfed`）。
- 测试分支：`backend/testing-agent-ui-20261117`，直接继承此代码基线，不改写旧历史或旧测试分支。
- 本轮验证在提交前的相同源码工作区完成；归档时未重跑测试、未压测。单元检查和构建结果来自本会话执行输出，原始控制台日志未单独落盘，不将手写摘要冒充原始日志。
- [界面浏览器原始报告](ui/report.json)、[记忆回归原始报告](memory/report.json)。两份 JSON 共记录 12 组通过场景，模型请求均为本地/确定性模拟响应，不是新一轮真实供应商联调。
- 每份归档文件按实际 Git blob 字节核对 SHA-256，见 [manifest.json](manifest.json)。

## 截图

- [01-empty-desktop.png](ui/01-empty-desktop.png)
- [02-conversation-desktop.png](ui/02-conversation-desktop.png)
- [02-conversation-panel.png](ui/02-conversation-panel.png)
- [03-original-reference.png](ui/03-original-reference.png)
- [04-streaming.png](ui/04-streaming.png)
- [05-stopped.png](ui/05-stopped.png)
- [06-mobile.png](ui/06-mobile.png)
- [记忆回归：原文来源](memory/session-reference.png)

## 测试模拟器修正记录

首次编写本地 SSE 测试模拟器时，先遗漏 assistant role，之后又在多次模型调用间重复使用同一个消息 ID，导致工具执行状态不完整。修正模拟器消息角色和每次调用的唯一 ID 后，7 组界面检查通过。保留最后一次修正前的 [失败截图](fixture-before-fix.png) 作为过程记录；它不是最终结果，也不是生产模型故障。旧失败 JSON 已被复跑覆盖，没有人为重造。

旧截图粉色方框是 Playwright 默认密钥遮罩，新的脚本仅遮罩可见输入框，不再遮挡折叠后的无关位置。未更改先前分支中的截图。
