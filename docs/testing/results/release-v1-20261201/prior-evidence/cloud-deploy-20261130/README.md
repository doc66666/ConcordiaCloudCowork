# 2026-11-30 低配云服务器部署验收

访问 https://49.232.205.234 ，发布源提交 `8eadfc01f3b1aa77787b1844e64378940791f756`。

- `journey-results.json`：8 个真实浏览器功能流程通过；两份独立用户上下文，真实 HTTPS/WSS，Agent 真实模型调用 2 次。
- `restart-results.json`：全部容器停启后，同一篇协作正文和保存文件逐字一致，1 项通过。
- `server-verification.txt`：三个数据库备份在隔离临时库恢复成功；最终内存/磁盘、容器 OOM/重启状态及旧服务停用状态。
- `ops-verification.txt`：健康检查、ACME 出站访问、证书状态、配置哈希。
- `journey-*.png` 和 `restart-restart-persistence.png`：上述流程的真实浏览器截图。
- `browser-smoke.mjs`：本次浏览器验收工具；需要当前电脑的 Playwright/Chromium 和私有 fixtures 路径。journey 会创建测试数据，不能用相同 fixture 直接重复注册；restart 读取已有测试数据。
- `restart-initial-assertion-results.json`、失败截图：保留一次测试工具误报。CodeMirror 的 `innerText` 包括远端光标姓名标签，不能当作纯正文；已修正为提取 `.cm-line` 并排除 `.remote-caret`，预期值来自实际键入的两行文字，再次检查通过。没有修改后端或改写服务器文档。

没有压测；没有整台云主机重启；卷归档只做哈希检查，实际恢复演练仅针对三个 PostgreSQL dump。备份只在本机，尚无异地副本。没有宣称容灾或并发能力已验收。

密码和模型密钥保存在被忽略的私有目录，不属于本证据目录。测试截图里的示例邮箱为本次生成的测试账号。

部署与运维说明：`deploy/compose/small-server/README.md`。本目录按仓库规则被忽略，后续按既有约定独立保存到测试分支，不混入业务分支。
