# 用户验收问题修复结果

日期：2026-11-30。分支：`agent`，起点 `7bee2481fa43de6afce71fe2d8533deafb71c63e`。对应[六批修复计划](user-audit-remediation-plan.md)。本轮已修改代码并完成定向功能回归，没有压测。修复源码提交为 `6b3b5b2`（后端）与 `057a6cb`（前端），测试归档放独立分支，原Git历史保留。

## 修复内容

| 原问题 | 本轮实现 | 用户可见的变化 |
| --- | --- | --- |
| UX-004，UX-002部分：旧请求借用新账号重发 | `api.ts`固定请求登录代次与sid，刷新前后、返回响应前核对；登录变化中止旧请求。`sessionSync.ts`用BroadcastChannel、localStorage及页面恢复检查同步状态。共享Cookie操作仍使用Web Lock。 | 切换账号后，旧标签的创建、聊天和Agent任务停止，不再借新账号完成旧操作；旧响应不能覆盖新页面。 |
| UX-001：普通文件或Agent草稿丢失 | 新增IndexedDB文件草稿存储与全局“本地草稿”入口，编辑时保存可恢复模型，按账号隔离；Agent未保存Blob接入同一存储。清理草稿校验revision。 | MD/TXT/CSV/XLSX/DOCX刷新后可恢复；被移出空间或登录失效后仍可由原账号下载已输入内容。存储失败明确提示“未能落盘”。 |
| UX-002：退出不能撤销同次登录的旧令牌、票据、WS | 增加稳定`login_session`，JWT、刷新家族和ticket携带同一sid；刷新和退出锁同一家族行。退出在同一数据库事务写撤销状态和Outbox，提交后更新Redis。每个Collaboration按sid关闭本机连接。 | 一次退出撤销该次登录的全部访问令牌、未使用票据及已有连接；同账号另一独立登录仍能使用。旧标签不能清掉新账号Cookie。 |
| UX-005：归档后继续实时编辑 | 归档事务读取实际permissionVersion并写`WORKSPACE_ARCHIVED`事件；每节点保存空间版本下限，关闭空间内已连接和等待JOIN的连接，拒绝迟到鉴权结果。 | 归档快速停止双端编辑与群聊，当前正文仍可导出，其他空间不受影响。 |
| UX-006：Office保存丢回执后生成重复副本 | 一份草稿固定副本目标名，保存前记录内容SHA-256；异常进入“结果待核对”，核对原目录、目标、创建人及实际下载内容。目标名和待核对状态随草稿落盘。 | XLSX/DOCX丢回执后不能盲目再建副本；能确认已经保存，或确认未到达后重试原目标。原件不被覆盖。 |
| UX-003：普通请求错误误报500 | GlobalExceptionHandler分别处理404/405/415并保留ApiResponse及Allow等响应头；400与真正服务异常保留原语义。 | 提示与错误原因一致，不把不存在路径当成后端崩溃。 |

真实浏览器还发现两个遗漏并已修正：XLSX恢复后单元格输入组件没有同步恢复数据；Netty服务端主动关闭后再次回显Close帧，Chromium报协议错误。现在恢复会重新初始化表格，Close握手只响应一次，撤权连接正常返回4403。MQ订阅标签也已覆盖两个新增撤权事件，避免枚举支持但实际未订阅。

## 主要实现入口

- 前端身份：[api.ts](../../frontend/web/src/api.ts)、[sessionSync.ts](../../frontend/web/src/sessionSync.ts)。业务请求不再用空身份偷偷恢复Cookie；首次打开页面恢复登录是单独流程。
- 草稿：[drafts.ts](../../frontend/web/src/file-editing/drafts.ts)、[LocalDrafts.tsx](../../frontend/web/src/file-editing/LocalDrafts.tsx)、[FileEditor.tsx](../../frontend/web/src/file-editing/FileEditor.tsx)、[Agent文件工具](../../frontend/web/src/agent/fileTools.ts)。
- 登录家族：[LoginSessionService](../../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/identity/service/LoginSessionService.java)、[RefreshSessionService](../../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/identity/service/RefreshSessionService.java)。Redis键统一由`LoginSessionKeys`构造，命中直接判断；未命中读数据库，用SETNX回填后重读，避免覆盖并发撤销标记。
- 撤权广播：[PermissionOutboxPublisher](../../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/shared/mq/PermissionOutboxPublisher.java)、[PermissionInvalidationServiceImpl](../../backend/services/collaboration-service/src/main/java/com/concordia/cloudcowork/collaborationservice/service/impl/PermissionInvalidationServiceImpl.java)、[ConnectionRegistryServiceImpl](../../backend/services/collaboration-service/src/main/java/com/concordia/cloudcowork/collaborationservice/service/impl/ConnectionRegistryServiceImpl.java)。每台机器只持有自己的Channel，MQ通知各节点，保留周期复核；未给每条Yjs增量新增SQL查询。
- 数据库：[V010](../../backend/services/core-service/src/main/resources/db/migration/V010__login_sessions_and_workspace_revocation.sql)。只增加迁移，没有修改已执行的旧迁移。

## 功能验收

| 范围 | 结果 |
| --- | --- |
| 前端Vitest | 33个测试文件，234项通过 |
| Java Surefire | Core 223项通过、74项跳过；Collaboration 106项通过、62项跳过；0失败。跳过的是环境条件控制的集成测试，不能计为已通过。 |
| 前端生产构建 | 通过；仍有Agent/Office依赖分块超过500KB的提示，本轮未处理包体积。 |
| 真实Chromium定向场景 | 27项通过：文件10、身份4、归档/双人协作3、HTTP错误4、真实模型Agent1、草稿边界3、基础设施恢复2。部分场景分别覆盖五种文件。 |

浏览器连接真实Core、双Collaboration、Rust Chat、Yjs Codec、PostgreSQL、Redis、RocketMQ和S3兼容存储。注册、编辑、刷新、退出、恢复、聊天等通过页面操作；数据准备及精确断言使用项目API。丢回执、IndexedDB失败、Redis/MQ暂停等为显式故障注入，不是全套Mock。Agent使用真实模型完成3次调用，强制退出后取回原账号草稿并确认服务器原件未被覆盖。

发布前另做了提交范围验证：原234项前端测试与27项浏览器场景运行于包含既有未提交Agent MCP/Skill扩展的工作区，本次没有把这些扩展混入提交。以修复源码 `057a6cb5b3db9d35f677aa97d35aba63f7acc9df` 建立隔离工作区，前端29个测试文件、218项测试和生产构建通过；共享依赖目录需要临时Vitest文件访问白名单，产品配置未改。没有声称在此提交版本上再次运行27项浏览器测试。具体日志见测试归档。

本机低流量实测（不是性能指标或SLA）：

- 退出后两个Collaboration连接分别在518/517毫秒关闭；旧JWT与未使用ticket被拒绝，独立登录保持有效。
- 归档后两端分别在378/384毫秒关闭。
- 暂停MQ时，HTTP仍拒绝已撤销登录；WS由默认30秒周期复核兜底，本次17,441毫秒关闭。MQ恢复后Outbox补发，重复投递无副作用。
- 删除撤销状态缓存后，上一代JWT仍被拒绝，并从数据库回填REVOKED。验证使用未进入单个jti黑名单的旧JWT，确保确实走到了登录家族查询。
- 暂停Redis返回明确503，不误清登录或放行；恢复后原账号继续使用。

完整记录与截图：[本轮修复验收报告](https://github.com/doc66666/ConcordiaCloudCowork/blob/c572ee5f7cd95da49497a5b0e2217992a32ec777/docs/testing/results/user-audit-repair-2026-11-30/evidence/repair-20261130/修复验收报告.md)，[测试归档入口](https://github.com/doc66666/ConcordiaCloudCowork/blob/c572ee5f7cd95da49497a5b0e2217992a32ec777/docs/testing/results/user-audit-repair-2026-11-30/README.md)。测试分支为 `backend/testing-user-audit-repair-20261130`，归档固定提交为 `c572ee5f7cd95da49497a5b0e2217992a32ec777`。原始本地目录继续保留。保留前面三轮审计及本轮失败重测证据，没有覆盖成“全部一次通过”。

## 升级与边界

1. 本轮不是无停机滚动升级。V010的新外键要求先创建登录家族，旧Core无法继续写新的刷新家族；新Collaboration内部权限请求也要求sid。先上线草稿保护并提醒用户保存，再停止旧入口/Core/Collaboration，备份数据库，由新Core执行Flyway，启动匹配版本的所有Collaboration和前端，健康后开放入口。不要混跑旧Core与新数据库。
2. 无sid的旧访问令牌会被拒绝。有有效刷新Cookie时可恢复为带sid的令牌，否则重新登录。现有刷新家族会回填到login_session。严格sid校验没有旧令牌永久豁免。
3. 当前前端使用同源代理；改为跨域部署时，需允许`X-Session-ID`请求头和相应Cookie/CORS配置。这个头只表示客户端预期会话，不是身份凭据。内部服务仍使用原有服务凭据。
4. 草稿是浏览器本地备份，不跨设备同步；每账号最多32份/64MiB，单份20MiB。清除站点数据会删除草稿；落盘失败时仅内存暂存，必须及时下载。恢复发现远端版本不同会转为只读，不能自动覆盖他人的修改。
5. DB、Redis、MQ不是跨系统原子事务。Outbox保证撤权事件可重试；Redis状态查询不可用时拒绝未知状态并返回503；MQ失联时仍存在周期复核窗口。不是“所有故障下立即关闭”。
6. Office核对是确定目标与内容的有限去重方案，不是通用exactly-once接口。没有新增复杂幂等平台，也未扩展现有Office格式兼容范围。
7. 本轮未压测，未遍历任意进程崩溃组合、跨机网络分区或生产滚动升级。正常路径、关键用户丢稿/错身份故障和指定恢复路径已通过；不把未执行的测试记为通过。

测试使用隔离数据库、Redis容器、对象存储卷和MQ主题/组，结束后清理并停止本轮启动的服务。原有项目数据与Git历史保留。
