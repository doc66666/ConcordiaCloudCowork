# 用户验收修复与回归记录（2026-11-30）

本分支只归档功能验收材料；开发分支是 `agent`。源码基点：[`057a6cb5b3db9d35f677aa97d35aba63f7acc9df`](https://github.com/doc66666/ConcordiaCloudCowork/commit/057a6cb5b3db9d35f677aa97d35aba63f7acc9df)。保留原Git历史，没有压测。

## 结果与范围

- [本轮修复验收报告](evidence/repair-20261130/修复验收报告.md)：六组问题修复，真实Chromium 27个定向场景通过，包含五种文件、真实模型Agent、双协作节点、Redis/MQ故障恢复。
- 原验收工作区含既有但未提交的Agent MCP/Skill改动：前端234项、Java329项通过（136项环境型测试跳过）。这些Agent改动未混入此次产品提交。
- 为验证本次提交可以独立使用，另外从源码提交创建隔离工作区：前端29个文件、218项测试通过，生产构建通过。共享已有node_modules以控制开销；只给临时Vitest配置增加该依赖目录的文件访问白名单，未修改产品配置。原先被路径限制拦截的日志也保留。
- 原27个真实浏览器结果属于上述完整验收工作区，未宣称又在排除Agent扩展后的提交版本上重复跑了一遍浏览器。
- 实测双节点退出关闭518/517毫秒，归档378/384毫秒；MQ暂停时周期复核17,441毫秒关闭，恢复后Outbox补发成功。不是性能SLA。

## 原问题证据

- [第一轮全面验收](evidence/user-audit-20261130/用户级全面功能验收报告.md)
- [第二轮查缺补漏](evidence/user-audit-20261130-r2/第二轮查缺补漏报告.md)
- [第三轮范围确认](evidence/user-audit-20261130-r3/第三轮检查报告.md)

这些历史报告保留当时结论；“未修复/未推送”等字样描述当时状态，不表示最终仍失败。每轮截图、结果JSON及本轮失败重测记录分别保存，不用成功结果覆盖失败证据。

## 检查入口

- [最终浏览器及原工作区测试汇总](evidence/repair-20261130/summary.json)
- [本次提交版本前端测试](evidence/repair-20261130/publish-frontend-tests.log) · [构建](evidence/repair-20261130/publish-frontend-build.log)
- [Java计数](evidence/repair-20261130/java-counts.json) · [清理核对](evidence/repair-20261130/cleanup-verification.json)
- [XLSX草稿恢复截图](evidence/repair-20261130/files-draft-xlsx.png) · [存储失败提示](evidence/repair-20261130/draft-boundaries-storage-failure-visible.png)
- [元数据](metadata.json) · [文件哈希](SHA256SUMS.json)

模型密钥、访问令牌、私钥、工作区补丁备份不入库。测试账号仅用于已删除的隔离数据库。Markdown本地链接已调整用于浏览器阅读，原始文件仍在本机；调整列表记录于metadata。SHA256针对归档后的实际字节，`.gitattributes`防止证据被换行转换。

脚本是本次执行记录，含本机路径和环境假设，不是通用一键CI。复现须先准备隔离数据库/Redis/S3/MQ主题和服务、浏览器运行时，再在原test-results目录结构下运行；不要直接指向真实用户空间。测试环境已清理，原有项目数据和未提交Agent工作保留。
