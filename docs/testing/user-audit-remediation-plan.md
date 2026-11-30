# 用户验收问题修复计划

更新：2026-11-30。基线：`agent` 分支 `7bee2481fa43de6afce71fe2d8533deafb71c63e`，包含当前已有但未提交的 Agent 改动。

本计划已于2026-11-30按用户授权完成六批修复和功能回归，已按后端、前端和验收说明分别记录提交，保留原Git历史。下面保留原问题与验收目标，实际实现、测试结果及部署注意事项见[修复结果](user-audit-remediation-result.md)。修复前第三轮采用真实浏览器、实际本地服务和隔离数据，16项定向检查中9项通过、7项暴露问题；失败项包含旧问题的更多触发方式，不代表新增7个缺陷。

## 1. 当前应修的六组问题

| 编号 | 优先级 | 已确认影响 | 修复批次 |
| --- | --- | --- | --- |
| UX-001 | P1 | 普通文件刷新丢草稿；成员资格失效导致编辑器卸载时也丢；登录被服务器撤销后重新登录无法恢复。主动退出取消确认、正常站内导航可以保留。 | 2 |
| UX-002 | P1 | 同浏览器退出不影响其他标签的部分JWT和旧WS；退出前签发的未使用ticket仍能JOIN；旧甲标签退出还会撤销新乙账号的刷新会话。 | 1、3 |
| UX-003 | P3 | 不存在路径、错误HTTP方法、不支持的Content-Type被统一异常处理成500；畸形JSON、缺少上传file字段已正确返回400。 | 6 |
| UX-004 | P1 | 旧甲页面401刷新后，文件夹创建和群聊发送会以乙的身份重放。Agent本轮因卸载取消阻止了写入，但仍需要统一API边界保障。 | 1 |
| UX-005 | P2 | 空间归档只刷新缓存，没有投递权限事件。默认配置下，旧WS仍能短暂编辑并广播，实测约24.8/28.5秒后才由周期复查关闭。 | 4 |
| UX-006 | P2 | Office首次另存副本：服务端保存成功、浏览器未收到回执，再次点击保存会生成两个不同副本。XLSX已复现，原件未被覆盖；DOCX同一代码路径，尚未单独复现。 | 5 |

三轮证据分别保存，第一、二轮报告没有覆盖：

- [第一轮：完整用户功能验收](https://github.com/doc66666/ConcordiaCloudCowork/blob/c572ee5f7cd95da49497a5b0e2217992a32ec777/docs/testing/results/user-audit-repair-2026-11-30/evidence/user-audit-20261130/用户级全面功能验收报告.md)
- [第二轮：查缺补漏](https://github.com/doc66666/ConcordiaCloudCowork/blob/c572ee5f7cd95da49497a5b0e2217992a32ec777/docs/testing/results/user-audit-repair-2026-11-30/evidence/user-audit-20261130-r2/第二轮查缺补漏报告.md)
- [第三轮：范围确认与验收证据](https://github.com/doc66666/ConcordiaCloudCowork/blob/c572ee5f7cd95da49497a5b0e2217992a32ec777/docs/testing/results/user-audit-repair-2026-11-30/evidence/user-audit-20261130-r3/第三轮检查报告.md)

优先级含义：P1优先处理身份错误和用户内容丢失；P2处理授权传播窗口和重复副本；P3完善错误语义。本次没有认定任何P0故障。

## 2. 实施顺序

建议按下面六批实施，每批形成可独立审阅的变更和回归记录。完成一批后再进入下一批；不能把第一批的浏览器通知当成后端退出功能已完全修好。

### 第1批：固定请求身份，停止跨账号重放

主要改动：[api.ts](D:/ConcordiaCloudCowork/frontend/web/src/api.ts:145)、[App.tsx](D:/ConcordiaCloudCowork/frontend/web/src/App.tsx:200)，以及相关API/Agent测试。

1. 请求开始时记下用户ID和“本次登录”的代次。刷新同一次登录的access token不改变代次；退出、切换账号、重新登录必须改变代次。
2. 401后可以尝试刷新，但刷新结果的账号或登录会话与请求起点不同，立即返回明确的`SESSION_CHANGED`，**不能重发原请求**。同账号重新登录也是新的登录会话，不能仅比较userId。
3. 响应返回时再核对请求归属，旧会话的迟到响应不能写进新账号的页面状态。对于服务器可能已经提交的请求，提示结果待核对；取消请求不等于回滚服务器。
4. 复用现有`concordia-auth-cookie` Web Lock，在锁内校验登录状态再操作Cookie。添加BroadcastChannel通知，内容仅含退出/切换事件、会话标识与代次，不传JWT、密钥、Cookie或文档正文。
5. 用轻量共享状态标记补充后台标签的恢复检查，在发请求、恢复可见时核对；不要只依赖异步广播。收到退出通知后停止本标签任务和连接，**不再替另一个标签重复调用服务端logout**。
6. 旧标签发现共享Cookie已属于新登录，禁止直接发送logout去清新Cookie。第3批还会在服务端校验这个边界，浏览器检查不是安全授权依据。

第3批完成前先用浏览器登录代次拦截；完成后以服务端稳定的sessionId/sid核对会话。保留正常同账号刷新、同标签请求合并和跨标签Cookie轮换互斥。

验收标准：

- 两账号、两个标签分别测试创建文件夹和群聊发送：乙名下不能出现甲旧页发起的操作。
- 旧甲标签退出不能撤销乙的刷新会话；迟到响应不能覆盖乙页面。
- 同一次登录的正常401刷新仍可成功；刷新接口断网/503时不能误判用户已退出。
- Agent跨身份写入停止；停止后不执行下一工具；已经入库的操作提示待核对，不谎称已撤销。

### 第2批：在退出编辑器前保住草稿

主要改动：[App.tsx](D:/ConcordiaCloudCowork/frontend/web/src/App.tsx:265)、[MemberPanel.tsx](D:/ConcordiaCloudCowork/frontend/web/src/MemberPanel.tsx:83)、[FileBrowser.tsx](D:/ConcordiaCloudCowork/frontend/web/src/FileBrowser.tsx:65)、[FileEditor.tsx](D:/ConcordiaCloudCowork/frontend/web/src/file-editing/FileEditor.tsx:19)。

仅给beforeunload加一项条件，只能改善刷新提醒，解决不了服务器撤权或登录失效引起的组件卸载。因此分两步：

1. 统一浏览器刷新、关闭文件标签、离开空间、退出登录的dirty检查，把普通文件纳入现有提醒。提醒是补充措施，不能依赖浏览器始终允许弹窗。
2. 在编辑过程中保存本地草稿，复用原生IndexedDB使用方式，独立于React组件生命周期。不要等卸载或beforeunload才开始异步落盘。

本地草稿至少记录：用户ID、空间ID、节点ID、原文件版本、文件名/格式、编辑内容或可恢复的编辑器数据、修改时间。文本存文本，表格/富文本存可序列化状态；不保存Token、编辑租约或可执行对象。按内容变化短暂合并写入，避免每个按键重新生成完整Office二进制。设置单份和总量上限；存储失败时明确提示并保留下载入口，不能静默丢弃旧草稿。

权限失效时立即停止服务端操作，但本机已输入的内容仍可导出。重新登录后只向同一账号提供恢复；被移出空间时只允许导出已有本地内容，不恢复上传权限。恢复到编辑器前检查远端版本，版本不同先提示比较，不自动覆盖。

成功保存后，仅清理与该次确认内容对应的草稿，不能让迟到回执清掉更新后的草稿。用户主动丢弃才删除本地副本。Agent已有历史和Yjs outbox不替代普通文件草稿；Agent未保存文件遇到强制会话切换也要纳入恢复验收，不重做它的整个记忆系统。

验收标准：

- MD/TXT/CSV/XLSX/DOCX分别验证刷新、关闭、成员移除、登录失效后的恢复或下载。
- 同账号重新登录能取回；其他账号看不到；已撤销权限不能再上传。
- 本地存储写失败要可见，不能显示“已保留”却没有落盘。
- 正常切换聊天/成员页面、成功保存和用户确认丢弃不回归。

### 第3批：退出真正绑定一次登录，贯通JWT、票据和现有连接

这是涉及后端最多的一批。当前JWT只有`sub/jti/iat/exp`等，刷新记录已有`familyId`，但两者未关联。复用这个稳定family标识，不用用户级封禁代替单次登录退出。

主要代码：`CredentialServiceImpl`、`RefreshSessionService`、`JwtService`、`AuthController`、JWT校验器、Core和Collaboration两侧`WsTicketDataDto`、票据签发/消费、`ConnectionRegistryService`、MQ撤权消费链路。

预定契约：

- JWT增加`sid`，标识一次登录的刷新家族。初次登录先建立family，再签JWT；refresh轮换令牌但保持sid。
- 给family一个稳定的撤销状态和并发控制位置。建议增加轻量family状态记录，刷新和退出锁同一条记录，保证退出提交后不能再签发该family的新有效会话。不要依赖恰好锁住某一代refresh token行。
- logout核对当前JWT的sid与刷新Cookie归属。两者指向不同会话时，拒绝清除新会话Cookie并告知身份已变化；处理access token过期时仍能安全退出当前正确family的路径。
- 已登录页面的刷新/退出请求携带预期sid，服务端核对它与Cookie所属family是否一致；它用于检测会话变化，不作为身份凭据。首次打开页面从Cookie恢复登录是单独的初始化路径。不能在旧JWT失效后简单去掉Authorization，就无条件退出另一账号的新Cookie。
- HTTP验证同时检查JWT和family撤销状态。Redis缓存family状态，未命中读DB并回填；继续按已有Key类封装键。Redis不可用时返回明确暂不可用，不放行未知状态，不误报密码错误。
- 退出事务撤销family并写Outbox；提交后尽快同步缓存。未确认撤销状态生效时不向客户端假报“已完成退出”，失败由Outbox补偿。DB、Redis和MQ不宣称是一个跨系统原子事务。
- ticket携带sid。签发、消费/JOIN、周期复核都检查该登录会话仍有效；旧票据不能仅因TTL未过就加入。
- 本机Channel索引增加sid维度。`LOGIN_SESSION_REVOKED`事件广播到每个Collaboration实例，各自关闭匹配sid的连接；本机无需持有其他机器的Channel。保留周期复核兜底。
- Rust Chat现有用户授权继续交给Core验证，确保拒绝已撤销sid；无需在Rust和TS各复制一套登录框架。

Outbox仍复用已有领取、批量投递、重试和各节点消费链路。表增加必要session字段，并以不同事件类型约束必需字段。会话撤销事件不属于某个空间，不能用workspaceId=0伪造空间；这需要新Flyway迁移和消费者校验调整，不能只给枚举加一个值。

**实际部署说明**：V010增加了刷新记录到登录家族的外键，旧版Core不能继续写入新的刷新家族，因此本轮采用协调停机升级，不承诺新旧Core混跑。先发布草稿保护并提醒保存，停止旧Core/Collaboration写入与连接，再由新版Core执行迁移并启动匹配的Collaboration和前端，全部健康后开放入口。旧无sid访问令牌会被拒绝；有效刷新Cookie可以换取带sid的新令牌，否则重新登录。不要为了兼容永久放行旧无sid令牌。详细步骤见修复结果。

验收标准：

- 同浏览器同一family的全部旧JWT、未消费ticket、已建立WS均失效。
- 同账号另一台独立登录设备继续工作，不实现“退出一次踢所有设备”。
- 刷新与退出少量交错请求、消息重复、进程重启、MQ暂断恢复后，撤销不被新令牌或迟到JOIN绕过。
- 默认条件下检查缓存即时拒绝和事件关闭延迟；MQ故障时检查周期兜底。绝不靠每条Yjs更新查SQL实现。

### 第4批：空间归档加入权限事件闭环

主要改动：`WorkSpaceServiceImpl.archiveWorkspace`、Outbox数据库约束/枚举、发布与消费消息模型、连接索引、`PermissionInvalidationServiceImpl`。

1. 归档事务内，更新空间并获取**数据库实际增加后的permissionVersion**，写`WORKSPACE_ARCHIVED`事件；写事件失败必须一起回滚。
2. 空间级事件允许userId为空，带workspaceId和新版本。第3批的迁移方案需一并预留这个事件类型和字段约束。
3. 每台Collaboration记录该空间最高撤权版本，再关闭该空间全部本机连接，包括等待JOIN的连接；迟到鉴权结果要检查这个版本。不能复用“某空间某用户”的查询后只关闭一个人，也不能扫描全部历史成员逐人发事件。
4. 重复/乱序事件幂等处理，保留现有缓存刷新和30秒周期复查。

验收标准：甲乙连接不同Collaboration节点；归档后，两端停止同步，已输入内容可导出，新ticket被拒绝，群聊停止，其他空间不受影响。事件暂未送达时的安全窗口必须明确，不能只看HTTP已404就宣称撤权完成。

### 第5批：Office副本保存结果不确定时禁止盲目重建

主要改动：[FileEditor.tsx](D:/ConcordiaCloudCowork/frontend/web/src/file-editing/FileEditor.tsx:74)，必要时复用Agent现有的“不确定保存”提示语义。

先做小修，不立即引入通用幂等平台：为一次另存草稿固定目标名和请求标识；网络超时/中断后进入`uncertain`状态，保留草稿并暂停再次创建。提供“核对保存结果”和下载入口。通过原目录中的确定目标定位并核对服务端结果；不能因为查找失败就立即随机换名重发，更不能把普通用户预先占用同名文件当成自己的成功。

若要实现一键安全重试，再给统一上传接口加入有作用域的幂等键，绑定用户、空间、目标及内容摘要；相同键相同请求返回原结果，不同内容冲突。那是第二步增强，不能让第一步止损被这个扩展拖住。

验收标准：分别用XLSX、DOCX测试“入库成功但丢回执”，重复点击不新增副本，原件不被覆盖，可下载草稿并确认已保存内容；请求尚未到达服务器的失败也能明确恢复，不永久卡在禁用状态。

### 第6批：还原HTTP错误语义

主要改动：[GlobalExceptionHandler](D:/ConcordiaCloudCowork/backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/shared/handler/GlobalExceptionHandler.java:15)。

明确处理框架的资源不存在、方法不支持、媒体类型不支持等异常，分别返回404/405/415并保持ApiResponse格式。400、401、403及数据库真正故障保持原语义，保留405的Allow等必要响应头。500兜底只用于未预期服务故障，不能把数据库错误也一律改400。

验收标准：未知路径404、错误方法405、不支持Content-Type415、畸形JSON/缺file字段400；前端有可理解提示；服务故障仍可重试，不暴露堆栈或凭据。

## 3. 测试与版本管理

每批先补能稳定复现的少量针对性测试，再做相关真实浏览器路径。会话撤销和归档两批才需要双Collaboration实例；其余单实例、1～2个测试用户即可。不做性能压测，不为凑数字重复完整测试套件。

最后跑一轮小型闭环：登录 → 创建空间/文件 → 邀请 → 双人编辑/聊天 → Agent编辑 → 降权/移除 → 归档 → 退出/切换账号 → 草稿恢复。明确检查服务器结果和用户看到的状态，而不只看请求200。

既有未提交Agent改动继续保留，实施前32份已有修改/新增文件的哈希核对一致（本计划随后仅更新实施状态）。未改变分支或改写Git历史；原始测试记录/截图已整理到独立测试分支 `backend/testing-user-audit-repair-20261130`，归档地址见[修复结果](user-audit-remediation-result.md)。

**完成状态**：六批均已实现；前端234项测试通过，Java329项通过、136项环境型测试跳过，真实浏览器27个定向场景通过。未做压测。另在排除既有Agent扩展的提交版本上通过218项前端测试和生产构建。后续按[修复结果](user-audit-remediation-result.md)检查部署兼容边界，无需重复泛化验收。
