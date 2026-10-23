# 普通文件、两人用户旅程与成员管理验收归档

归档日期：2026-10-23。开发工具归档基线 `a3549c8600a83b13a9e4a390e375f2fa0817c20f`，测试结果独立保存在 `backend/testing-files-members-20261023`。

## 结果

| 原始运行目录 | 结果 | 说明 |
| --- | --- | --- |
| file-e2e-ad15ec21762e | 失败，2 个通过 | 驱动错误地期望 FILE 申请协作票据返回 409；实际契约为 400。保留原报告。 |
| file-e2e-f9d417503081 | 失败，5 个通过 | 邀请测试请求漏填 expiresInHours；保留原报告。 |
| file-e2e-214fd2f4d8b0 | 11/11 通过 | 真实 Core/PG/Redis/RustFS：上传下载、精确字节、权限、边界、故障和清理。 |
| user-journey-26574d42a19a | 11/11 通过 | 注册、邀请、聊天、两人编辑与光标、离线合并、进程重启恢复、文件、撤权、删除、退出。 |
| user-journey-740eb35c3c65 | 失败，6 个通过 | 加严冷恢复时驱动未处理 RECOVERY_IN_PROGRESS；不是一次成功恢复验收。 |
| user-journey-87c9004a3ef2 | 11/11 通过 | 补齐有界重连；删除临时 Redis 文档日志后 PG 恢复一致；S3 HEAD 验证实际删除。 |
| user-journey-307e58d7d1e2 | 11/11 通过 | 成员页面阶段复验：额外验证列表、所有者保护、非管理员拒绝、降级角色及移除列表；55 次 HTTP 请求。 |

7 次运行的 cleanupErrors 均为空。失败记录未删除、未覆盖。归档包含 45 份原始文件（约 151 KB）：七轮摘要与服务日志、6 份后端 Surefire 文本摘要、1 份前端 Vitest 缓存结果；`manifest.json` 逐文件记录原路径、字节数与 SHA-256。

后端文本摘要对应当日 58 项单元测试及 31 项 PostgreSQL schema 测试。前端最后执行为 65/65 通过，TypeScript/Vite 构建通过；Vitest 缓存只证明其中列出的测试文件结果，完整终端输出没有保存，不能将缓存当作逐断言报告或构建日志。

## 来源和边界

- 原始执行时 HEAD 为 `a2b8ad5` 且工作树有修改。报告保留当时的 source 字段，不回填新 SHA。不宣称针对归档提交重新执行过测试，也不保证每次早期运行都对应最终脚本版本。
- 开发历史依次保留：`189e732` 普通文件后端，`b167396` 前端文件/注册/成员页，`a3549c8` 可复用联调工具和文档；测试分支从最后一项分出，只增加结果。
- 测试采用实际 Core、Rust Chat、Netty、Yjs codec、PG、Redis、RocketMQ 与 S3；不是负载测试。一个 Collaboration 实例，Nacos 关闭。Node 客户端复用前端 YjsDocument，但用内存 Outbox 代替真实 IndexedDB；不覆盖浏览器视觉、输入法、存储配额或集群吞吐。
- 应用生成日志已由原驱动脱敏；本次按字节复制，未新增密钥、JWT、数据库转储、JAR、EXE、node_modules 或包含环境属性的 Surefire XML。自动扫描命中“logout invalidates bearer and refresh session”是测试名，不是令牌。
- 没有重新压测或重新运行功能测试；本次仅提交、归档与推送。旧测试分支、标签、失败记录保持不变。

复跑入口：开发分支中的 `backend/services/core-service/scripts/file-e2e.mjs` 与 `backend/services/yjs-codec/scripts/user-journey.mjs`；具体条件见 Core FILES.md 和 docs/testing/two-user-journey.md。
