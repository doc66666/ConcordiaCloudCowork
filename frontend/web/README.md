# Concordia 协作工作台

当前版本（2026-12-11）：空间助手支持渐进式跨会话记忆、任务中途压缩、联网搜索、空间原图读取与压缩后的原图恢复。模型配置含 API Key 按登录账号保存在本机浏览器，新对话和刷新会沿用；不会上传到 Concordia，公共设备使用后可在设置清除。历史使用 IndexedDB，不会自动重放工具操作。见[联网与上下文说明](../../docs/agent-context-and-web.md)、[记忆系统](../../docs/agent-memory.md)。

Agent 业务工具已补齐创建空间、文件夹、普通文档、邀请成员、同空间移动与重命名，复用现有接口、权限、版本和文件锁。2026-11-17 已切换到自行定义的 LangGraph 状态图；见[状态图与执行规则](../../docs/agent-state-graph.md)、[业务工具说明](../../docs/agent-business-tools.md)。

2026-10-28：`agent` 分支新增客户端 LangChain.js 空间助手，入口在顶部“空间助手”。支持模型调用、身份/目录工具、流式输出与取消，以及普通 MD/TXT/CSV 文件的独占许可、客户端下载修改和上传保存。文件编辑区聚焦时申请 HUMAN 许可，打开标签页不申请；保存请求必须带租约 token 与 rowVersion。当前 Agent 可直接在客户端改写完整文本、DOCX基础正文、XLSX单元格，再上传原文件；不走网页模拟操作。DOCX复杂排版不保留，XLSX公式不重算，Yjs不走附件覆盖接口。配置、源码和边界见 [Agent 文件编辑说明](../../docs/agent-file-editing.md)。

> 当前状态（2026-10-25）：右侧 CodeMirror 编辑区、多文件标签、协作光标、实名聊天与独立邀请入口、文件预览。正文仍是已有 Y.Text 协议。聊天配置见 [Chat README](../../backend/services/chat-service/README.md)，文件配置见 [FILES.md](../../backend/services/core-service/FILES.md)，跨服务验收见[两人用户旅程](../../docs/testing/two-user-journey.md)。

React + TypeScript + Vite；当前连接真实 Java API，不使用假空间或假文件数据。

## 本地启动

1. WSL Docker 中启动已有 PostgreSQL、Redis。Java 应用用 `local` profile 在 Windows 启动（8080）；密钥沿用仓库 `.secrets` 中现有开发密钥。
2. 在此目录运行：

```powershell
npm ci
npm run dev
```

打开 <http://127.0.0.1:5173/>。只监听本机，不暴露到局域网。Vite 将 `/api` 代理至 `http://127.0.0.1:8080`，无需放宽后端 CORS 或关闭认证。

如后端端口不同，启动前设置 `$env:API_TARGET='http://127.0.0.1:其他端口'`。需要 Node 22.12+（本机已用 Node 24 验证）。

本地 seed 账号：`alice@concordia.local`，密码 `DevPass123!`。仅限开发环境，与数据库密码不是同一个概念。页面不会预填或保存密码。

## 已实现

- 注册、登录、退出、通过 HttpOnly Refresh Cookie 恢复页面刷新后的会话。注册要求显示名称、邮箱及 12–128 位密码；成功后回到登录，不自动登录。
- Access Token 仅在内存，不写 localStorage/sessionStorage。单页并发刷新合并，同源多页通过 Web Locks 串行轮换 Cookie（支持该 API 的浏览器）。
- 空间列表分页、新建空间、切换空间。
- 选中空间后进入左侧“成员与权限”：每页 50 人、刷新、修改角色、确认移除。OWNER 管理非 OWNER；ADMIN 仅管理 EDITOR/VIEWER，不能授予 ADMIN；其他成员只查看。显示姓名（邮箱），批量资料查询限制在当前空间成员范围。
- 逐层目录浏览、面包屑、按 ID 翻页、筛选已加载名称（不是全空间搜索）。
- 创建文件夹/文档条目、重命名、目录选择式移动。
- 永久删除前要求输入完整名称；删除包含文件夹全部后代，无恢复入口。
- VIEWER 隐藏修改按钮；后端仍是最终授权依据。
- 版本冲突保留报错，不自动覆盖、不自动重试；网络失败提示先确认服务端结果。
- 文档在右侧自动连接的 CodeMirror 编辑区打开，支持行号、搜索、缩进和 Java/JS/TS/Python/JSON/Markdown 高亮；最多同时打开 8 个文件标签。切换标签、进入聊天或成员页时保持编辑器与连接；关闭未确认保存的文档会提示。票据 → WebSocket → JOIN → Y.Text 同步沿用已有实现，保留自动重连、IndexedDB 待发送更新和恢复草稿。
- 远端光标和选区由 Yjs 相对位置解析，显示彩色姓名（邮箱）标签；悬停标签变透明。远端文本变更映射本地光标且不计入本地撤销历史；本地多段编辑在一次 Yjs 事务中应用。
- 普通 FILE 上传上限 10 MiB。点击名称先在标签页预览，下载为单独操作；上传文件不自动转换成可协作的 Yjs 文档。
- PNG/JPEG/GIF/WebP 图片、PDF 翻页、UTF-8 文本、CSV、XLSX 只读预览。XLSX 在独立 Worker 解析，限制 5 MiB 压缩文件、32 MiB 声明解压大小和 8 秒解析时限；最多显示 10 张工作表，每表 500 行、50 列。不计算公式或执行链接；文本最多 2 MiB。PDF 使用本地 PDF.js Worker 与 Canvas，不依赖浏览器内嵌插件。
- Rust Chat 私聊、空间群聊和邀请卡片，采用会话列表、对话气泡、底部输入区。已授权的聊天查询通过内部批量接口补齐姓名（邮箱）；当前使用有界 HTTP 轮询，不是聊天 WebSocket。
- 空间页、聊天页和成员页均提供“邀请成员”。填写已注册用户邮箱并选择编辑/只读角色，创建 24 小时邀请；接收人在私聊卡片上接受/拒绝，动作仍交 Core 校验，消息体不能指定任意调用地址。

## 验证

```powershell
npm test
npm run build

# 确保 Java 和 Vite 都已启动；仅允许 localhost。
$env:TEST_EMAIL='alice@concordia.local'
$env:TEST_PASSWORD='DevPass123!'
npm run test:api
```

单元测试使用模拟请求；`test:api` 通过真实 Vite 代理验证登录、Cookie 轮换、目录创建/列表/重命名/移动/删除、同名冲突及旧版本拒绝。仅删除脚本本次创建的节点，最后通过现有归档接口归档测试空间（数据库保留该空间的归档记录）。不会删除用户已有空间或节点。不要针对生产环境执行。

浏览器验收：两个独立登录会话 → 发送邀请 → 私聊卡片接受 → 打开同一文档 → 双向编辑并核对文本 → 查看彩色光标及悬停效果 → 打开第二文档并切换标签 → 切到聊天再返回 → 查看 XLSX/CSV/图片/PDF/文本 → 刷新后检查已保存正文。

2026-10-25 本轮验证：76 项前端测试、3 项 Java 控制器测试、3 项 Rust 单元测试通过；真实服务的 8 项资料/聊天权限接口检查通过。浏览器以两账号在 127.0.0.1 与 localhost 隔离会话，完成上述邀请、双向同步、标签保留与五种格式预览；DOM 排除光标装饰后核对两端正文一致，实际测得悬停标签 opacity=0.18。没有压测；Rust 独立 PostgreSQL 契约测试本轮未执行，真实链路使用当前演示数据库中的专用验收空间。原始截图/JSON 暂存在仓库忽略的 `target/manual-demo-20261025/` 与 `target/ui-tests-20261025.json`，两轮报告和截图已单独归档到 [backend/testing-web-experience-20261025 的固定提交](https://github.com/doc66666/ConcordiaCloudCowork/blob/21bade36d5593702057bdc2bb7ef4f21c397cdd7/docs/testing/results/web-experience-2026-10-25/README.md)，包含来源说明和 SHA-256 清单。归档时未重新执行测试。

同日体验复查：检查登录/注册、空间导航、文件标签和预览、聊天与邀请、成员管理。修复聊天跨页面草稿丢失和不确定发送重试编号丢失；草稿保存在本次登录的内存中，刷新/关闭页面及退出登录会提醒，成功发送即清除，账号间隔离。离开有未同步文档的空间会确认，留在同一空间切换聊天/成员页不会关闭编辑器。补充预览失败重试、成员资料按 100 人分批加载及暂时断网时保留姓名、历史消息滚动位置保持与回到底部、邀请错误的中文说明、弹窗焦点恢复、标签键盘导航、当前文件和未同步状态标记。统一工作台配色、卡片、按钮、间距；导航与目录可收起，手机聊天为单列，打开文件后自动收起目录。

体验复查验证：83 项前端测试及 TypeScript/Vite 构建通过；真实浏览器确认草稿跨页面保留、快捷键发送、未注册邮箱邀请错误且保留输入、成员资料、XLSX/PDF 预览、弹窗默认焦点与 Escape 返回、390×844 窄屏聊天和编辑器布局。未同步导航拦截、预览请求失败恢复、发送失败重试/旧回执、150 人资料分批及跨空间隔离通过自动化测试覆盖。本轮不做压测，不代表浏览器崩溃后聊天草稿可恢复；未增加聊天草稿的磁盘持久化。记录在 `target/ux-polish-tests.json`，截图在 `target/manual-demo-20261025/ux-*.png`。首屏主脚本仍约 1.09 MB（gzip 371 KB），构建存在体积提示，尚未完成按页面懒加载优化。

同日视觉美化：统一深绿导航、浅色工作区、空间欢迎插画和卡片，完善文件类型/下载图标、编辑器配色、聊天气泡、姓名邮箱层次及成员头像，保留手机布局。83 项前端测试及 TypeScript/Vite 构建通过，桌面与 390×844 手机页面完成视觉检查；主脚本大包提示仍存在。报告、摘要和 5 张截图独立保存在[视觉美化测试分支的固定提交](https://github.com/doc66666/ConcordiaCloudCowork/blob/fb7f322835a4039f066fc6d6b626e3f76bae3086/docs/testing/results/web-visual-2026-10-25/README.md)。验证发生于提交前工作区，归档没有重跑测试或压测，也不代表新增全链路验收。

## 边界

仍没有富文本排版、Office 文档编辑、DOCX/PPT/XLS 预览、分片上传或聊天已读回执。普通上传文件只读；不能把 XLSX 预览等同于协作表格。超限或不支持的文件显示明确提示与下载入口，不自动下载。此轮验证不代表所有文件格式、浏览器和生产规模都已经验收。

成员页面仅接现有接口：`GET /workspaces/{id}` 复核本人角色，`GET /workspaces/{id}/members?limit=50&offset=...` 列表，`PATCH /workspaces/{id}/members/{userId}` 提交 `{role}`，`DELETE` 同路径移除。修改成功后重新拉取数据，失败不自动重复修改，要求刷新核实。后端仍做最终授权，并沿用现有 Outbox/MQ 使旧连接失效。

完整正文需要 Core、Collaboration（`local,realtime-dev,content`，HTTP 8081 / WS 8082）、codec、Redis 和正文 PostgreSQL；即时撤权/删除清理还需要真实 RocketMQ 和 `mq-dev`，按 [Collaboration README](../../backend/services/collaboration-service/README.md) 配置。聊天使用 8092，Vite 的 `/api/v1/chat` 单独代理过去（可用 `CHAT_TARGET` 覆盖）。文件存储还需启用 FILES.md 中的配置。

关闭文档标签、切换到其他空间或退出登录会断开；当前空间内切换文件、聊天、成员页保留已打开的标签与连接。异常断线按客户端策略重连并申请新票据，终止性权限拒绝不会无限重试。票据 URL 仅在内存，localStorage 只保存随机 deviceId。默认 Origin 白名单为 http://127.0.0.1:5173 与 http://localhost:5173。

`rowVersion` 是源节点版本，不是目录快照版本；删除以服务端执行时的全部后代为准。当前 Java API 返回数字 Long，暂时遵循这一契约，未来超出 JavaScript 安全整数范围时必须统一升级 ID 序列化。

开发代理仅由 `npm run dev` 提供。`npm run build` 生成 `dist/`；部署需要静态站点同源代理 `/api` 到 Java 服务，并配置 HTTPS/生产 Cookie。`npm run preview` 只是静态构建预览，不是现成生产部署。

目录：`api.ts` 管请求和认证；`App.tsx` 管登录/空间；`FileBrowser.tsx` 管文件操作；`components.tsx` 仅放共用图标、弹窗、提示。不引入全局状态框架或额外服务分层。

构建/代理配置参考 [Vite 官方文档](https://vite.dev/config/server-options.html#server-proxy)。
