# 编辑工作台与用户体验验收 · 2026-10-25

## 来源与结论

两轮功能开发和界面验收的独立归档，**没有压测**。原开发基线 `6c88f283ecfc3a3441e6856112e90a4771c00329`；工程打包提交 `0663f48d55cc65ec2c0f46d20d260802210b5dfd`。两轮执行时均为未提交工作树，第一轮早于第二轮的体验调整；这里的代码提交 SHA 用于定位最终工程，不能当成原始执行 SHA。本次提交归档没有重新执行测试。

| 验证 | 结果 | 证据 |
| --- | --- | --- |
| 第一轮前端 | 76 通过，0 失败 | [完整 Vitest 报告](evidence/round-1/frontend-tests.json) |
| 第二轮前端 | 83 通过，0 失败 | [完整 Vitest 报告](evidence/round-2/frontend-tests.json) |
| Java 定向测试 | 3 通过 | [用户资料 2 项](evidence/round-1/UserProfileControllerTest.txt)、[内部聊天 1 项](evidence/round-1/InternalChatControllerTest.txt) |
| Rust 单元测试 | 3 通过，1 个独立 PostgreSQL 契约测试未执行 | [当时的验证汇总](evidence/round-1/browser-and-validation-summary.json)；没有单独保留 Rust 原始终端日志 |
| 真实资料/聊天权限接口 | 8 项通过 | [接口结果](evidence/round-1/profile-functional.json) |
| 真实浏览器 | 双端协作、邀请、光标、多标签及预览；第二轮导航/草稿/手机体验 | [第一轮记录](evidence/round-1/browser-and-validation-summary.json)、[第二轮观察汇总](evidence/round-2/browser-and-build-observations.json) |
| TypeScript / Vite 构建 | 最终通过，仍有主包体积提示 | 第二轮观察汇总；不是新执行的终端日志 |

## 两轮交付内容

- 右侧 CodeMirror 编辑器替换调试弹窗：行号、语法高亮、文件标签、Yjs 双向编辑、远端彩色光标和悬停透明姓名标签。
- 图片、PDF、UTF-8 文本、CSV、XLSX 标签内只读预览，保留明确的下载入口。
- 独立邀请入口、私聊邀请卡片、姓名（邮箱）展示；服务端按权限范围提供资料。
- 聊天草稿跨页面保留，失败重试沿用消息编号；未同步文档的离开提醒、预览失败重试、成员分批查询、历史消息滚动保持。
- 桌面/手机布局、侧栏与目录折叠、当前文件高亮、标签键盘切换、弹窗输入焦点与返回焦点。

## 界面证据

![第一轮双人光标](evidence/screenshots/round-1-remote-caret.png)
![光标标签悬停透明](evidence/screenshots/round-1-caret-hover.png)
![第二轮桌面工作台](evidence/screenshots/round-2-desktop-editor.png)

[手机聊天](evidence/screenshots/round-2-mobile-chat.png) · [手机编辑器](evidence/screenshots/round-2-mobile-editor.png)

## 保留边界

普通上传文件为只读预览，尚不支持 Office 编辑、DOCX/PPT/旧 XLS 预览；表格限量且不计算公式。聊天草稿只在本次登录内保留，刷新/退出前提醒，不保证浏览器崩溃后恢复。主脚本约 1.09 MB（gzip 371 KB），尚未完成按页面懒加载。功能验收不等于生产容量或全浏览器兼容性认证。

JSON 报告只格式化并替换绝对仓库路径，保留用例、时间和状态；PNG 保留原字节，仅选取合成测试账号和专用验收空间截图。未提交含本地凭据的 fixture、启动脚本、环境文件、运行日志或含无关真实账号的聊天截图。每份文件的原始/归档 SHA-256 见 [manifest.json](manifest.json)，`.gitattributes` 禁止证据行尾转换。原有测试分支和记录未覆盖。

复跑单元测试使用工程中的 `npm test`、`npm run build`；浏览器步骤见工程 `frontend/web/README.md`。不要将本归档中的观察汇总当作可自动复跑的浏览器脚本。
