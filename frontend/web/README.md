# Concordia 最小前端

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

- 登录、退出、通过 HttpOnly Refresh Cookie 恢复页面刷新后的会话。
- Access Token 仅在内存，不写 localStorage/sessionStorage。单页并发刷新合并，同源多页通过 Web Locks 串行轮换 Cookie（支持该 API 的浏览器）。
- 空间列表分页、新建空间、切换空间。
- 逐层目录浏览、面包屑、按 ID 翻页、筛选已加载名称（不是全空间搜索）。
- 创建文件夹/文档条目、重命名、目录选择式移动。
- 永久删除前要求输入完整名称；删除包含文件夹全部后代，无恢复入口。
- VIEWER 隐藏修改按钮；后端仍是最终授权依据。
- 版本冲突保留报错，不自动覆盖、不自动重试；网络失败提示先确认服务端结果。
- 文档弹窗展示元数据与实时连接诊断：申请票据 → WebSocket 握手 → 自动 JOIN 与当前权限复核 → 确认加入后手动发送 PING 并显示 PONG。不是正文编辑器。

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

没有成员管理页面、注册页、上传/下载、正文编辑或 Yjs。WebSocket 仅验证鉴权、JOIN 和 PING，不修改文档。原有后端接口仍可独立使用。不要把当前页面当成完整协作产品。

实时诊断需同时启动 core（local，8080）和 collaboration（local,realtime-dev，HTTP 8081 / WS 8082），以及 Redis。打开文档后点击“建立实时连接”再“发送测试消息”；关闭弹窗/切换空间/退出登录会断开，不自动重连。失败后手动重连始终重新申请票据。票据和 URL 仅在内存中，localStorage 只保存随机 deviceId。默认 Origin 白名单为 http://127.0.0.1:5173 与 http://localhost:5173；浏览器不提供握手 HTTP 错误详情，页面显示通用失败提示。

`rowVersion` 是源节点版本，不是目录快照版本；删除以服务端执行时的全部后代为准。当前 Java API 返回数字 Long，暂时遵循这一契约，未来超出 JavaScript 安全整数范围时必须统一升级 ID 序列化。

开发代理仅由 `npm run dev` 提供。`npm run build` 生成 `dist/`；部署需要静态站点同源代理 `/api` 到 Java 服务，并配置 HTTPS/生产 Cookie。`npm run preview` 只是静态构建预览，不是现成生产部署。

目录：`api.ts` 管请求和认证；`App.tsx` 管登录/空间；`FileBrowser.tsx` 管文件操作；`components.tsx` 仅放共用图标、弹窗、提示。不引入全局状态框架或额外服务分层。

构建/代理配置参考 [Vite 官方文档](https://vite.dev/config/server-options.html#server-proxy)。
