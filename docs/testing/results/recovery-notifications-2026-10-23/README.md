# 异常恢复通知功能验收归档

归档日期：2026-10-23；测试分支 `backend/testing-recovery-notifications-20261023`，从开发提交 `8d99d0d2159d4e7fff4b28f555755d0bc5eb4cc9` 分出，仅添加本目录的测试证据，不修改业务代码。

## 结果与范围

- 真实用户旅程 `7bd19af502d0`：**14/14 通过，清理错误 0**。原始摘要和七份服务日志完整保留在 `evidence/user-journey-7bd19af502d0/`。
- 本轮新增：真实冷恢复 DEGRADED 群聊卡片；Chat 停机后 FAILED 终态通知的耐久交接、失败记录及恢复补发；两段确认丢失和过期租约重领后不重复生成卡片，以及拒绝伪造事件、非法状态和同 ID 不同内容。
- 原有登录、邀请、两人协作/光标、离线合并、文件、撤权、删除与注销流程一并通过。成员被移除后不能再读空间群聊；卡片使用既有权限边界。
- Java 定向测试 7/7，保留三个 Surefire 文本摘要；前端 67/67，保留 Vitest 文件级结果缓存。Rust 单元测试 3/3、Java 打包和前端构建通过，但当时完整终端输出未另存；不把缓存当成逐断言结果或构建日志。Rust 独立 PostgreSQL contract 测试为默认 ignored，本轮真实 PostgreSQL/HTTP 由用户旅程覆盖。

12 份证据，共 25,298 字节；`manifest.json` 记录原路径、大小与 SHA-256。文件按字节复制，局部 `.gitattributes` 禁止证据自动换行转换。归档前已核对源文件哈希，提交后再核对 Git blob 哈希。

## 不夸大的验证边界

- 执行时 HEAD 为 `9a6768ede9345a3e3e8b6f2bb3e6e8c2ab0ba110`，工作树包含本轮修改；原 summary 的 source/artifacts 字段不回填新提交。后续提交归档不等于针对新 SHA 重测。
- 只运行一个 Collaboration 实例、两个真实账号；真实 Core/Chat/Collaboration/codec、PG/Redis/MQ/S3。Feign 使用显式地址、关闭 Nacos；没有负载测试，也没有多物理机高可用验收。
- DEGRADED 由真实 Redis 文档日志丢失后的冷恢复产生；FAILED 终态和过期领取/确认丢失是隔离测试库中的故障注入，并非新增恢复算法或真实杀死多个领取节点的验证。
- 客户端复用生产 YjsDocument，Node 内存 Outbox 替代浏览器 IndexedDB；不覆盖浏览器视觉、输入法、存储配额。卡片 UI 使用组件测试，不声称经过人工页面验收。
- 原驱动已脱敏日志；归档不包含密钥、数据库转储、JAR、EXE、node_modules 或包含环境属性的 Surefire XML。原报告与本轮本地证据保留，旧测试分支和失败记录不变。
- 本次归档没有重跑测试、启动服务或压测。源码分三笔普通提交保留：`236148e` 后端可靠投递，`04839d0` 前端系统卡片，`8d99d0d` 可复用测试工具和说明。

复跑与实现说明：开发分支中的 `docs/testing/two-user-journey.md`、`backend/services/chat-service/README.md`。后续运行应新建结果目录/分支，不覆盖本次证据。
