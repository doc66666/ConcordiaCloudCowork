# ConcordiaCloudCowork 架构基线

> 状态：Accepted / 当前开发基线
>
> 更新：2026-10-20，按项目所有者决定正式接纳文档软亲和路线
>
> 验证状态（2026-10-21）：`aa93985` 已完成云端正确性、双 JVM 故障及限定负载验证；真实 Nacos/MQ 全链路、多物理机和长期内存平台仍待验收。本轮新增诊断/计时不继承旧性能成绩，未本地压测。具体版本、结果和边界见 [交接指引](testing/cloud-concurrency-handoff.md)。

## 1. 本次正式决策

当前方案是：**Java 控制面与实时集群 + 文档软亲和 + 共享 Redis 增量日志 + 通知唤醒/轮询兜底 + 独立 PostgreSQL 批量耐久 + 周期快照。**

这不是继续保留一个待选实验，而是原有设计的更新。日常开发在 `backend/development` 继续；`backend/testing` 承载后续验收与结果归档；实验分支保留论证过程和提交历史。工程、契约及必要回归源码一起整合，不 squash、不重写旧提交。

本文件替代 2026-09-16 的“严格 Single Writer、owner lease/epoch、逐批 SQL 后才 ACK”的起步设想。旧文档保存在 Git 历史；其他早期路线图、总体调研或协议草案若仍描述该设想，应视为历史/未来候选，不能反过来覆盖本基线。认证决策仍遵循 ADR-0005。

采用依据与边界：

- 100 更新/秒的同版本长测中，亲和的同步轮次比连接分散少约 51.1%；这不是 CPU 节约比例，也不是吞吐翻倍。
- 该组亲和的远端应用 p95 并未低于分散组；较明显的延迟改善主要来自通知唤醒。
- 200 更新/秒时，两种路由都出现长期归档积压，瓶颈是反复合并、重写整份快照，不是单纯连接分散。
- 因此接纳低复杂度软亲和，并先拆开增量耐久与快照合并；不引入严格单主、强制迁移或每实例一台 PG。
- 新实现效果仍须在新环境验证。旧结果详见 [实时服务说明](../backend/services/collaboration-service/README.md) 和其引用的版本化报告，不能宣称新代码已通过测试或达到 500 人容量。

## 2. 服务与数据边界

| 组件 | 现在负责 | 不负责 |
| --- | --- | --- |
| core-service / Java | 登录会话、空间、成员、邀请、文件树、权限缓存、签发 WS ticket 与新连接选路、业务 Outbox | Yjs 正文事实与逐次广播 |
| collaboration-service / Java + Netty | WS 鉴权/会话、本机 Channel、增量接收与分发、背压、权限失效、归档、快照任务、恢复、Presence | 自行实现 CRDT 算法；跨服务直读 Core 数据库 |
| yjs-codec / TypeScript + 官方 Yjs | 校验 Yjs 二进制、合并更新与快照、物化文本 | 用户权限、ticket、路由、serverSeq、持久化决策 |
| chat-service / Rust + Axum | 文本私聊、空间群聊、邀请卡片、聊天历史；HTTP 轮询初版 | 自建身份系统、独立群成员副本、Yjs 正文、WS/多节点验收 |
| Chat PostgreSQL 逻辑库 | 会话、JSONB 消息、内部投递 inbox | Core 用户/空间/成员事实；每 Chat 节点一份不同历史 |
| 浏览器 / React + Yjs | 本地编辑/合并、IndexedDB 待确认更新、重连、相对光标、恢复草稿 | 决定权限或伪造云端耐久确认 |
| Core PostgreSQL | 用户/凭据/refresh session、空间/成员/邀请、document_node、业务 Outbox | 实时正文增量 |
| 独立文档 PostgreSQL | document_update、document_state、document_recovery，全部 collaboration 节点共享 | 每个应用实例一份不同的权威正文 |
| Core Redis | ticket、查询缓存、限流、令牌撤销与结构锁等 | 取代数据库业务事务 |
| 文档 Redis | 原子追加/序号/去重、共享更新日志、进度、临时 Presence、更新提示 | 无条件保证跨 Redis 灾难故障不丢已接收但未归档更新 |
| Nacos + OpenFeign | Java 服务发现、Core 内部权限调用；对新 WS 连接提供候选入口 | 文档所有权仲裁、连接迁移 |
| RocketMQ | 业务 Outbox 的权限/删除事件 | 每次按键的实时正文广播 |

登录与用户/权限暂不进一步拆服务，workspace 与 document 属于同一 Core 部署单元。服务内部应用接口可以协作，跨服务不共享 Mapper、实体 JAR 或数据库表。Java 仍掌握业务与基础设施主控；不增加纯转发的 Java→TS 包裹服务。

2026-10-22 新增最小聊天与邀请卡片，契约、鉴权委托与明确验证边界见 [Chat README](../backend/services/chat-service/README.md)。聊天暂不注册 Nacos，不消费 RocketMQ；Core 同事务 outbox 经 HTTP 可靠投递，Rust 幂等入库。2026-10-23 普通文件作为 Core 内 FILE 节点接入私有 S3（本地 RustFS），不新拆 File Service；同事务回收记录衔接对象删除，见 [FILES.md](../backend/services/core-service/FILES.md)。文档内附件引用、分片上传、搜索与更完整编辑器仍属后续阶段。Gateway、Kubernetes、分片、多地域不是当前必需前置条件。

## 3. 选路：软亲和不是严格单主

1. 浏览器携 Access Token 调用 Core 的 WS ticket 接口。
2. Core 验证文档可见性，读取 Nacos 的 collaboration 候选实例；仅接受 `realtime-enabled=true` 且具有合法 `realtime-public-url` 的实例。
3. 按 documentId 与公开 WS 地址做 rendezvous hashing，优先让同文档的新连接进入同节点。HTTP 管理端口不是 WS 端口。
4. Core 签发短时、一次性 ticket；浏览器连返回的地址。任一可信 collaboration 节点仍可以校验并消费票据，路由不是额外授权。
5. 连接失败时重新申请票据，携本次失败入口列表（最多 3 个，不含 ticket），在其余候选中选择。最多三次自动重试后保留本地草稿并提示手动操作。
6. 节点恢复、增减或发现列表变化只影响新连接，不强制搬迁已有健康 socket。此时同文档分散在多个节点是合法状态。

默认 `REALTIME_ROUTING_MODE=soft-affinity`。保留 `spread` 随机分散对照及 `fixed` 固定入口回退。不启 Nacos 的单节点开发必须显式设置 fixed。

Nacos 的健康视图不是即时故障证明。无可用候选返回 503；已有 WS 不因选路服务异常主动重置。客户端排除入口仅影响本次请求，不全局摘除节点、不接受客户端指定任意转发地址。当前不实现文档 leader lease、owner epoch fencing、槽迁移或负载感知热点迁移。

## 4. 一次更新的完整路径

    浏览器本地 Yjs 事务 + IndexedDB 待确认更新
        → 所连 Java 节点：连接权限状态 / 协议大小检查
        → 有界业务线程：TS codec 验证 Yjs 字节
        → 共享 Redis Lua：去重 + 分配 serverSeq + 追加日志
        → UPDATE_ACK（仅表示接收）
        → 本机提示 + Redis Pub/Sub 提示其他节点
        → 各节点按本机游标读取完整日志，向本机 Channel 分发
        → 浏览器 Y.applyUpdate / APPLIED
        → Java 后台批量写 PG 增量与 durable 水位
        → 提交后 PROGRESS.archivedSeq 推进
        → 浏览器删除被耐久确认覆盖的本地待确认记录

关键约束：

- 每个节点保存本机 socket 与游标是必要的；跨节点事实在共享 Redis/PG 中，不能把本机 Map 当作全局事实。
- Pub/Sub 仅是唤醒提示，不承载唯一正文。默认 `DOCUMENT_WAKEUP_ENABLED=true`，周期轮询始终保留，遗漏提示不能造成永久漏更新。
- 提示按文档合并，默认每 10ms 排出最多 64 个文档，待处理集合上限 1024 个；队列满可丢提示，不丢正文。远端提示不再重新广播。该窗口会增加少量唤醒等待，须用实测确认吞吐与尾延迟的权衡。
- 同步轮次使用一次同 slot 的 Redis `MGET` 获取 generation/head/archived；head 等于本机游标时跳过正文读取。真正读正文时仍保留代次校验，不用陈旧缓存冒充最新状态。
- 进度变化或新连接加入时仍发送 PROGRESS；相同水位默认每秒发送一次保活，避免每 100ms 给所有空闲连接重复发送。没有修改正文顺序、接收确认或耐久确认语义。
- Redis Lua 对同一文档序号、去重及追加做原子处理。幂等身份是文档 + clientInstanceId + clientSeq；重复身份不同内容是冲突，不静默覆盖。
- 必须按连续日志追赶。不得为了“继续运行”伪造不存在的更新或确认；缺口进入有限恢复流程。
- Netty EventLoop 不执行阻塞 SQL、Redis/RPC 等业务调用；worker 有队列、字节预算和等待时间限制，过载明确失败，不能使用无限队列。
- 当前每条新更新会调用 codec 的 validate，因此 codec 故障会阻止新更新被服务器接收。已有可编辑文档仍可写本地草稿；不能宣称“codec 完全停机仍正常云端编辑”。
- 不在每次编辑中执行 SQL 或经 MQ/Feign 向全部节点广播。Core 权限不是逐更新跨服务查询。

## 5. 两种确认、三个进度

| 名称 | 真实含义 |
| --- | --- |
| Redis head / serverSeq | 日志已接收的连续更新序号 |
| PG archived_seq（durableSeq） | 增量表已连续提交的水位；WS 字段仍名为 archivedSeq |
| PG snapshot_seq | snapshot 二进制真正覆盖的序号，可落后于 durableSeq |
| UPDATE_ACK | Redis 接收或识别出重复提交，不是最终保存确认 |
| PROGRESS.archivedSeq | PostgreSQL 增量提交完成后的保存进度 |
| APPLIED | 某浏览器已应用的进度，不是所有人都收到的证明 |

Yjs state vector 是 CRDT 的内部时钟，文件树 rowVersion/permissionVersion 是元数据/权限版本，不能与上述 serverSeq 混用。

## 6. 持久化、快照与重连

增量任务在同一短事务中批量 INSERT document_update 并推进 archived_seq；提交以后才发布 Redis 耐久水位。此链路不读大快照、不调用 codec merge。

快照任务独立调度。领取时短暂锁行，随后事务外读取已耐久增量、先合并 delta，再与旧快照合并。数量、字节量和批次间时间预算都有上限；CAS 写回校验原快照水位、恢复标识和删除状态，迟到计算不能覆盖新状态。失败保留原始增量，之后重试，不撤销已提交的耐久事实。

例：snapshot_seq=80、archived_seq=100，表示快照覆盖 1～80，81～100 已在 PG 增量表。客户端无需等待快照到 100 才得到保存确认。

JOIN 使用快照加后续日志；Redis 裁剪的历史从 PG 补齐。Redis 丢失时重建到 durable 水位，不只重建到旧快照；恢复降级基线同样要包含已耐久尾部。原始 PG 增量目前不因快照完成而删除，以支持重放、去重及 Redis 重建；历史容量治理是后续任务。

独立文档 PG 是一套共享逻辑存储，不与 Java 节点数量一一绑定。备份、复制和恢复目标须单独部署验证，不因有两个 Java 实例就声称存储高可用。

## 7. 权限、删除和 Presence

ticket 绑定用户、文档、客户端身份，Redis GETDEL 单次消费；JOIN 经受内部凭据保护的 OpenFeign 调用 Core 复核权限。用户/空间/成员/节点查询走共享 cache-aside，写事务校验仍以数据库为准。

Core 的权限/删除变更与 Outbox 同事务提交，Relay 有限并发投递 RocketMQ。各 collaboration 节点通过各自事件消费及本机连接索引，让相应权限或文档连接失效，周期权限复核作为补充。MQ 不是唯一正确性保证，不宣称 exactly-once。

永久删除接通禁写、Channel 关闭和后台正文批量清理；保留最小删除标记，旧 JOIN 不能重建已删除正文。HTTP 成功不等于所有节点清理任务已经执行完。

Presence 是 Redis 中带租约的临时状态，不进入正文增量/PG。光标使用 Yjs 相对位置，不靠全局整数光标偏移。当前展示上限 32 个连接，500 在线压测不能冒充已经验证 500 人光标展示体验。

## 8. 故障边界

| 故障 | 当前行为 |
| --- | --- |
| collaboration 节点退出 | 其 socket 断开，新票据换节点，重放未确认更新；其他节点继续 |
| 提示丢失 | 周期轮询从日志补齐，不依赖补发 Pub/Sub |
| 文档 Redis 不可用 | 不伪造接收 ACK；本地草稿和未耐久记录保留，有限重试 |
| PostgreSQL 不可用 | 在线 Redis 链路可能暂时继续，但 durable 不推进，客户端不清理待确认记录；积压和容量必须监控 |
| codec 不可用 | 新更新验证失败；归档已验证增量可继续，快照任务延迟；保留草稿 |
| Nacos 无可用实例 | 新 ticket 选路失败；已有连接不因选路失败主动关闭 |
| RocketMQ 暂停 | Outbox 保留、Relay 重试；撤权还依赖周期复核，不宣称即时一致 |
| 快照失败/超 8 MiB 上限 | 原始增量耐久不回滚，快照积压及重连成本上升，需告警治理 |
| 日志永久缺口 | 文档级有限恢复、保留证据及恢复标识；必要时明确降级/保留草稿，不无限重试或静默跳号 |
| 慢客户端/写入过载 | 有界排队、超时或断开并提示重连，不拖住所有连接 |

用户体验目标是尽量保留编辑能力和草稿，并准确显示保存状态，不是吞掉错误后虚假显示已保存。

## 9. 配置、升级与回退

- Java 业务默认软亲和；协作正文默认提示唤醒 + 轮询。fixed/spread 和关闭提示都保留作回退开关。
- 两个 Java 节点共享相同文档 scope、正文 Redis、正文 PG、ticket Redis；元数据广告各自可达的 WS 地址。
- 本机仍以 Windows/IDEA 调试 Java，WSL Docker 承载依赖；生产 wss 入口/代理、服务凭据与访问隔离需要单独配置。
- 参数当前为启动配置，不宣称已经接好 Nacos 热更新。
- 本轮新增 snapshot_seq 的语义迁移必须停止全部旧版 collaboration 后统一升级。旧版把 archived_seq 视为快照水位，禁止混跑或直接降回旧应用。
- 先正常重建 codec（含新 /merge-snapshots 路由），再启动新版协作服务执行 schema 升级。上次 worker-only Docker 补丁不适用于本次。
- 回退路由配置不需要回退 schema；代码/数据回滚需要兼容迁移或恢复备份。
- 本轮没有启动这些操作。具体参数与步骤集中在 [服务 README](../backend/services/collaboration-service/README.md)，不再增加一套独立启动文档。

## 10. 后续验收顺序

1. 在新环境编译及运行现有单元/集成测试，验证增量原子提交、codec 故障与持久化隔离、快照 CAS、删除竞态、旧快照追尾、Redis 丢失及恢复基线。
2. 验证真实 Core→Nacos→ticket→两个 WS 节点的路由、失败排除与旧新节点并存。历史负载代理是受控替身，不能替代此项。
3. 同版本比较 spread 和 soft-affinity，分别观测接收、远端应用、durable、snapshot 延迟与积压；再做长时间负载及节点故障。
4. 最后测试 500 在线、不同活跃编辑比例，独立发压端与后端资源。报告单机/集群环境、负载模型、错误率、完整一致性检查和限制。
5. 只有这些新结果才能用于新版本性能结论；当前不执行测试，不用历史报告代替。

默认设计已确定，但负载均衡热点策略、历史清理、存储 HA、codec 传输/验证成本等是否继续优化，必须由下一轮证据驱动。暂不为了架构展示增加强制 leader、每实例 PG、网关转发层或 MQ 正文广播。
