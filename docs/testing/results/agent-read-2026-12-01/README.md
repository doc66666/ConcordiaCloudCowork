# 工作空间内 Agent 快速读取验收

日期：2026-12-01（Asia/Shanghai）。已部署并实测源码：`a46f0b3551666cd507ebc6a46b51bccfd78b19b6`。

## 结论与范围

- 前端 242/242 测试通过；相关 Java 24/24（空间读取 4、Yjs 正文 5、文件服务 15）。依赖修复后 Core 的 19 项再次通过。
- 本地真实 Chromium UI 7/7：流式输出、取消、跨会话引用、IndexedDB 历史恢复、失败恢复与窄屏。这组业务接口与模型是测试替身。
- 云端真实 Chromium + 两个随机测试账号 8/8：真实 JWT、Core、Nacos/Feign、Collaboration、Redis、PG、codec、对象存储和文件租约；仅模型 SSE 响应为确定性工具调用替身，没有付费模型调用。
- 云端未出现浏览器 pageerror，临时空间已归档。用户原有空间未修改。没有并发压测。
- 新版本服务健康检查通过，Nacos 中 Core / Collaboration 各一个健康实例；应用零重启、未 OOM。保留原全栈单节点架构。

## 云端验证

1. 未选择工作空间不能发送 Agent 任务。
2. 创建隔离空间、两账号成员关系、目录、MD/CSV/DOCX/XLSX/实时文档。
3. 读取空实时文档后通过 WebSocket 实际写入，正文工具可看到新内容；旧水位缓存不复用，新水位重复读命中。
4. Agent 单次整树查询可发现子目录里的文件；批量读取多格式，跨空间节点 ID 未返回；重复读取同一 FILE 只传一次字节，没有 edit-lease 请求。长文分页及版本变化另有单测。
5. Agent 只读后，第二账号更新文件；Agent 随后取锁重读得到第二账号的新版本，再修改并实际上传，下载核对字节正确。
6. 另一用户真实聚焦文件编辑区：只读仍成功，但编辑取锁返回 FILE_EDIT_BUSY。
7. 用户成功读取并缓存后被移除成员：同一 Agent 任务的再次读取返回 WORKSPACE_NOT_FOUND；实时正文访问同样拒绝；公网内部接口 404、未登录公开读取 401。
8. 超出读取预算返回 413、旧版本返回 409、过大批次返回 400；对象存储访问前的大小拦截另有单测。

云端两次示例正文请求耗时为 71/81 ms（含公网往返），仅是功能请求样本，不能作为延迟分位数、吞吐或冷/热读性能结论。读取采用有界并行、批量元数据、版本缓存，没有新增服务。

## 修复与部署历史

- 最初编译发现新单测引用了不存在的错误枚举，已改为现有 DOCUMENT_NOT_ACCESSIBLE；旧“创建空间后切换任务目标”测试断言按本轮新规则更新。最终相关编译和测试通过。
- 首次上线 `d466d06` 的健康检查发现 Core 缺少 `spring-cloud-starter-loadbalancer`，Feign 无法通过 Nacos 建立客户端。诊断后终止该次健康等待并触发部署脚本回滚，旧 `8eadfc0` 恢复健康。
- `a46f0b3` 补齐依赖，重新构建并测试 Core，随后重新部署；健康检查及本次全部真实业务场景通过。保留首次失败切换日志，不把它删掉伪装成一次成功。
- 更新前已在服务器保存全量备份，旧发布目录和密钥配置保留。备份和 runtime.env 含真实凭据，不上传 Git。无需新增数据库迁移。
- 本目录只归档报告、日志和截图；JUnit XML 去除机器 properties，原测试用例结果保持不变。此前的测试分支与发行标签未改写。

## 证据

- [云端结果与请求清单](cloud/report.json)
- [只读汇总截图](cloud/03-agent-read-summary.png)
- [加锁重读保存](cloud/04-lock-reread-save.png)
- [人工编辑冲突](cloud/05-human-edit-lock.png)
- [撤权后缓存拒绝](cloud/06-revoked-cache.png)
- [UI 回归](ui/report.json)
- [最终健康状态](logs/agent-read-final-health.log)
- [文件校验和](SHA256SUMS)

复跑工具在对应源码的 `frontend/web/scripts/agent-read-browser.mjs`，配置说明见 `docs/agent-workspace-reading.md`。这些测试验证真实工具和权限链路，不评价模型自主规划质量，也没有新增 Agent 对 Yjs 正文的整包覆盖编辑能力。
