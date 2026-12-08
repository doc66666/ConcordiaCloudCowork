# 查询缓存：穿透、过期分散与 Spring AOP

本轮范围：用户、邮箱索引、空间、成员关系、文件树节点这五类已有基础实体缓存。不是“所有请求都加缓存”，也不缓存登录密码、JWT、票据、锁、限流结果或最终授权结论。本轮没有新增热点互斥重建/缓存击穿机制。

## 一次读取发生什么

```mermaid
flowchart TD
  A[业务组合查询] --> B[LookupDataService Spring 代理]
  B --> C{当前是写事务?}
  C -->|是| SQL[原 Mapper 查询]
  C -->|否| D[LookupCacheAspect: 按类型构造 key]
  D --> E{Redis 数据缓存}
  E -->|正常对象| R[返回独立实体副本]
  E -->|短期 null 标记| N[Optional.empty]
  E -->|未命中| F{完整布隆目录明确不存在?}
  F -->|是| N
  F -->|可能存在/未就绪| SQL
  SQL --> G{查询成功?}
  G -->|异常| X[抛出原异常 不缓存]
  G -->|有对象| H[回填 30–40 秒]
  G -->|没有对象| I[回填 null 5–7 秒]
```

Redis 不可用或缓存内容损坏时回源；不能把故障解释成空值，更不能直接当作有权限。布隆明确拒绝的随机 ID 不产生一个新的空值 key，避免攻击者用无限随机值占满 Redis。只有实际查库得到空结果才写短期空值。

空值以 JSON `null` 字符串表示，与 Redis key 不存在区分。新增对象若碰到此前的空值缓存，在提交后更新已有 key；原有 revision Lua 仍会阻止一个慢的旧查询覆盖新数据。

## AOP 的位置

`LookupDataServiceImpl` 只负责已有实体的数据库读取：

```java
@CachedLookup(value=DOCUMENT, type=DocumentNode.class)
public Optional<DocumentNode> document(long id) {
    return documents.findByNodeId(id);
}
```

`LookupCacheAspect` 根据枚举类型调用 `LookupCacheKeys` 拼 key，然后交给 `RedisLookupCache.get`。没有对用户输入执行 SpEL，没有按任意方法名匹配，也没有额外的 DTO 转换层。

权限组合仍在 `ReferenceDataServiceImpl`：检查用户状态、成员状态、角色、空间状态、节点所属空间和节点类型。布隆只回答“基础记录是否可能存在”，不能证明某个用户能访问某份文档。

刻意把加载器放到独立的 Spring Bean 中，避免同类 `this.xxx()` 调用绕开代理。新建/修改业务的写事务仍查真实数据库，保护事务中最新状态和带锁的授权复核。`@Transactional` 及原有数据库约束保留。

依赖是 Spring Boot 4 的 `spring-boot-starter-aspectj`。可参考 [Spring AOP 代理与同类调用限制](https://docs.spring.io/spring-framework/reference/core/aop/proxying.html)、[Boot AOP 自动配置](https://docs.spring.io/spring-boot/reference/features/aop.html)。

## 布隆过滤器如何保证不漏新数据

使用 Redis 原生 `SETBIT/GETBIT`，无需安装 RedisBloom 模块。固定算法版本 v1：2^21 位（256 KiB）、SHA-256 派生双哈希、7 个位置。预期 10 万个身份 key 时理论误判率约 0.015%；更多数据会提高误判率，结果是更多回源，不是放宽权限。一个用户有 ID 和邮箱两个身份，容量按所有身份总数计算。

key 都由同一工厂定义：

```text
ccw:lookup:v1:{user:123}:data
ccw:lookup:v1:{user:123}:data:revision
ccw:lookup:bloom:v1:{lookup-directory}:bits
ccw:lookup:bloom:v1:{lookup-directory}:generation
ccw:lookup:bloom:v1:{lookup-directory}:ready
```

数据和 revision 同 slot；布隆的三个 key 也同 slot。过滤器在 Redis 中共享，不能在每个 JVM 内各自维护不互通的目录。

1. 启动时按主键分页读取四张基础表，每页 500 行，加入所有已有身份，包括已离开/归档记录。完成前没有 `ready`，所有请求正常查库。
2. 冷启动/丢失后重建使用一个短数据库事务，对四张表加 SHARE 表锁，先等已在写入的事务提交，扫描期间阻止新写入交错；普通读取继续。等待锁最多 2 秒，事务预算 15 秒；失败后不发布完整目录，30 秒后重试。**表锁只用于目录初始化，不在正常请求或每次缓存 miss 时获取。**
3. 业务新增/更新通过现有 `xxxChanged` 钩子，在 `beforeCommit` 把身份加入位图，`afterCommit` 再刷新已经存在的缓存。即使数据库最终回滚，多出来的 bit 只造成误判/回源。
4. 删除时不清除位图中的 bit，因为不同身份可能共享位置；清 bit 会误伤其他真实记录。删除后的 miss 由短空值缓存吸收。
5. `ready` 必须对应相同 generation，bitmap 长度也必须正确。缺任何一项就停止负判断；后台重建。不同代次的重建不能发布旧 ready。

初始化完整性与新建同步比“写一个布隆 contains”更重要。布隆特性可参考 [Redis 布隆过滤器说明](https://redis.io/docs/latest/develop/data-types/probabilistic/bloom-filter/)。本项目采用 bitmap 实现，没有调用 `BF.*` 模块命令。

## 明确的故障取舍

读取侧：缓存或布隆故障可回源数据库。

写入侧：启用布隆时，如果提交前身份登记失败，数据库事务回滚，用户收到失败，不能让新建成功却无法读取。这里不能简单吞掉 Redis 错误继续提交，否则其他实例的完整目录可能漏掉新对象。必要时运维统一关闭 `LOOKUP_CACHE_BLOOM_ENABLED`，恢复原有缓存/数据库模式；不要让同一集群一部分实例关闭登记、另一部分继续按布隆拒绝请求。

升级到这一版本时所有 Core 实例都必须具备提交前登记逻辑，完成升级后再统一启用布隆。本次生产是单 Core 实例，无需滚动版本混跑。导入数据库、直接 SQL 新增基础记录、Redis 从旧备份恢复后，先关闭负判断并重建，再开放；不能绕过业务写入协议后仍声称过滤器完整。

## TTL 与防旧值回填

| 参数 | 默认 | 作用 |
| --- | --- | --- |
| LOOKUP_CACHE_TTL_SECONDS | 30 | 正常值最短有效期 |
| LOOKUP_CACHE_JITTER_SECONDS | 10 | 每次填充/刷新独立均匀采样 0–10 秒 |
| LOOKUP_CACHE_NULL_TTL_SECONDS | 5 | 空值最短有效期 |
| LOOKUP_CACHE_NULL_JITTER_SECONDS | 2 | 空值额外 0–2 秒 |
| LOOKUP_CACHE_BLOOM_ENABLED | true | 穿透第一层开关 |
| LOOKUP_CACHE_BLOOM_REPAIR_MS | 30000 | 未就绪目录重试间隔 |

参数在启动时读取，不假称已经实现 Nacos 热更新。small-server compose 将前五项透传到 Core；本地也可用环境变量或 application 配置。

revision 至少保留两倍**最大 TTL**，回填耗时过长则放弃回填，保持原有防 ABA 与事务提交同步逻辑。随机 TTL 只分散正常到期时间，不能解决 Redis 整体宕机、所有 key 被清空、热门 key 同时回源等其他问题。

## 验证入口

- `LookupCacheAspectTest`：真实 Spring 代理、规范 key、写事务绕过、原异常、TTL 区间。
- `LookupBloomRedisTest`：真实 Redis 冷启动、误判与空值、新建替换空值、位图丢失、多实例共享、慢空查询竞态。
- `LookupCacheRedisTest`：原有回填/刷新竞态、回滚、过期、损坏，更新空值语义。
- `ReferenceDataCacheIntegrationTest`：真实 PostgreSQL + Redis + AOP + 业务 Service，覆盖权限刷新、邀请接受、目录移动删除、新用户、登记失败回滚与初始化交错。
- 用户端浏览器回归覆盖注册登录、空间邀请与聊天、权限降级移除、文件和 Yjs 双端同步、Agent 操作与记忆。具体结果和截图仅放本轮独立测试分支。

没有压测。测试数据库与 Redis DB 15 隔离；生产浏览器回归只创建验收账号和空间，不修改用户原有数据。
