# Concordia 最小前端

> 当前状态（2026-10-23）：已具备注册登录、Y.Text 正文、断线草稿、聊天邀请和普通文件上传/下载。聊天配置见 [Chat README](../../backend/services/chat-service/README.md)，文件配置见 [FILES.md](../../backend/services/core-service/FILES.md)，跨服务验收见[两人用户旅程](../../docs/testing/two-user-journey.md)。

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
- 选中空间后进入左侧“成员与权限”：每页 50 人、刷新、修改角色、确认移除。OWNER 管理非 OWNER；ADMIN 仅管理 EDITOR/VIEWER，不能授予 ADMIN；其他成员只查看。现有接口仅含用户 ID，暂不扩展昵称/邮箱查询，也不增加转让所有权、暂停/恢复或退出空间功能。
- 逐层目录浏览、面包屑、按 ID 翻页、筛选已加载名称（不是全空间搜索）。
- 创建文件夹/文档条目、重命名、目录选择式移动。
- 永久删除前要求输入完整名称；删除包含文件夹全部后代，无恢复入口。
- VIEWER 隐藏修改按钮；后端仍是最终授权依据。
- 版本冲突保留报错，不自动覆盖、不自动重试；网络失败提示先确认服务端结果。
- 文档弹窗提供纯文本 Y.Text 协作：票据 → WebSocket → JOIN → 正文与在线状态；支持自动重连、IndexedDB 待发送更新和恢复草稿。
- 普通 FILE 上传上限 10 MiB，下载作为附件；不是 Yjs 文档，不进入协作编辑器。
- Rust Chat 私聊、空间群聊和邀请卡片；当前使用有界 HTTP 轮询，不是聊天 WebSocket。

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

浏览器验收：登录 → 新建空间 → 新建文件夹 → 进入目录 → 新建文档 → 重命名 → 移动至根目录 → 查看元数据 → 打开/取消删除确认 → 刷新页面检查会话恢复 → 退出。

## 边界

仍没有富文本编辑器、文件预览、分片上传或聊天已读回执。当前是最小可用开发前端，不是生产产品。

成员页面仅接现有接口：`GET /workspaces/{id}` 复核本人角色，`GET /workspaces/{id}/members?limit=50&offset=...` 列表，`PATCH /workspaces/{id}/members/{userId}` 提交 `{role}`，`DELETE` 同路径移除。修改成功后重新拉取数据，失败不自动重复修改，要求刷新核实。后端仍做最终授权，并沿用现有 Outbox/MQ 使旧连接失效。

完整正文需要 Core、Collaboration（`local,realtime-dev,content`，HTTP 8081 / WS 8082）、codec、Redis 和正文 PostgreSQL；即时撤权/删除清理还需要真实 RocketMQ 和 `mq-dev`，按 [Collaboration README](../../backend/services/collaboration-service/README.md) 配置。聊天使用 8092，Vite 的 `/api/v1/chat` 单独代理过去（可用 `CHAT_TARGET` 覆盖）。文件存储还需启用 FILES.md 中的配置。

关闭文档弹窗、切换空间或退出登录会断开；异常断线按客户端策略重连并申请新票据，终止性权限拒绝不会无限重试。票据 URL 仅在内存，localStorage 只保存随机 deviceId。默认 Origin 白名单为 http://127.0.0.1:5173 与 http://localhost:5173。

`rowVersion` 是源节点版本，不是目录快照版本；删除以服务端执行时的全部后代为准。当前 Java API 返回数字 Long，暂时遵循这一契约，未来超出 JavaScript 安全整数范围时必须统一升级 ID 序列化。

开发代理仅由 `npm run dev` 提供。`npm run build` 生成 `dist/`；部署需要静态站点同源代理 `/api` 到 Java 服务，并配置 HTTPS/生产 Cookie。`npm run preview` 只是静态构建预览，不是现成生产部署。

目录：`api.ts` 管请求和认证；`App.tsx` 管登录/空间；`FileBrowser.tsx` 管文件操作；`components.tsx` 仅放共用图标、弹窗、提示。不引入全局状态框架或额外服务分层。

构建/代理配置参考 [Vite 官方文档](https://vite.dev/config/server-options.html#server-proxy)。
