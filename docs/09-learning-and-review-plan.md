# 学习与自写代码计划

> 状态：Draft v0.1  
> 目标：不依赖大段生成代码，在项目推进中恢复基础并形成可独立解释的工程能力

## 1. 时间分配

每周 15–20 小时时建议：

| 类型 | 比例 | 说明 |
|---|---:|---|
| 编码与调试 | 55% | 自己写核心实现 |
| 定向学习 | 20% | 只学习当前阶段需要的知识 |
| 测试与故障实验 | 15% | 正常路径之外主动制造失败 |
| 文档与复盘 | 10% | ADR、周报、图和面试笔记 |

算法刷题时间单独计算，不从项目测试和复盘中挤占。

## 2. 学习原则

- 不先完整学习所有微服务课程再开工。
- 当前阶段没有调用场景的组件只了解概念，不写代码。
- 先读官方文档的最小相关章节，再看高质量二手资料。
- 每学一个概念，都在项目中写一个小实验或测试证明理解。
- 不背诵框架注解；重点理解线程、事务、网络和失败语义。

## 3. 分阶段知识清单

### Phase 0–1

- Java 21 基础、异常、泛型、集合、时间 API。
- Maven lifecycle、dependency management、multi-module。
- Spring IoC、MVC、Validation、Security filter chain。
- HTTP method/status/header/cookie/CORS/CSRF。
- PostgreSQL 事务隔离、索引、唯一约束、执行计划。
- MyBatis 参数绑定和动态 SQL。
- Docker image/container/volume/network/health check。

### Phase 2–3

- Java NIO、Selector、Reactor。
- Netty EventLoop、pipeline、handler、ByteBuf。
- WebSocket handshake、frame、ping/pong、close。
- JUC：ConcurrentHashMap、队列、线程池、volatile、happens-before。
- 背压、有界队列、慢消费者。
- TypeScript、React 和 Tiptap 的项目必需部分。
- Yjs update、state vector、awareness、relative position。

### Phase 4–5

- 幂等、at-least-once、durable ACK。
- WAL、checkpoint、snapshot、replay。
- 一致性哈希/rendezvous hashing。
- lease、fencing、split-brain。
- gRPC/HTTP 内部协议和服务发现。
- Nacos 注册、订阅、健康与配置。

### Phase 6+

- Transactional Outbox。
- RocketMQ 顺序、事务、重试、DLQ 和积压。
- Elasticsearch 倒排索引、mapping、版本和 reindex。
- S3 multipart/presigned URL。
- Micrometer、Prometheus histogram、trace context。
- JVM heap/direct memory、GC、JFR。

## 4. 每个主题的学习闭环

以“唯一索引”为例：

1. 用自己的话解释它解决什么问题。
2. 写一个没有唯一索引的并发测试，观察重复数据。
3. 加唯一索引并捕获冲突。
4. 决定 API 应返回什么错误。
5. 记录它和应用层 `exists` 检查的区别。

以“fencing token”为例：

1. 画出锁过期但旧线程继续运行的时序。
2. 写两个模拟 owner。
3. 给第二个 owner 更大 epoch。
4. 验证旧 epoch 的数据库条件更新为 0 行。
5. 写成自动化故障测试和 ADR。

## 5. 向 AI 求助的四级规则

### Level 0：独立完成

先自己读错误、日志和官方文档，至少尝试 30–60 分钟。

### Level 1：请求提示

提供目标、代码、错误、已经验证的假设，请求排查树，不要代码。

### Level 2：请求评审

自己提出 2–3 个方案，让 AI 找反例、事务窗口和测试遗漏。

### Level 3：请求最小示例

只在 API 使用或框架配置阻塞时，请求 10–30 行最小 isolated example，然后自己整合。

### Level 4：请求完整实现

仅用于非核心脚手架、一次性迁移或在明确决定后节省机械劳动。合并前必须重写/解释关键部分并补测试。

核心协议、认证、owner/fencing、可靠消息和性能优化原则上不直接使用 Level 4。

## 6. 卡住时提供的信息

一次有效求助应包含：

```text
目标行为：
实际行为：
最小复现步骤：
相关代码：
完整错误/日志：
依赖版本：
已经尝试：
当前猜测：
希望得到：提示 / 原理 / 评审 / 最小示例
```

这既提高帮助质量，也训练真实工作中的故障沟通。

## 7. 每周自测问题

- 本周新增代码中，哪一段我无法不看代码解释？
- 如果依赖在提交前/后宕机，状态会怎样？
- 哪个并发条件只有应用层检查，没有数据库或协议兜底？
- 哪条日志能让我在五分钟内确认故障位置？
- 哪个测试只是覆盖代码，没有验证业务不变量？
- 如果面试官要求删除一个组件，我能说明替代方案吗？

## 8. 阶段口试

每个里程碑完成后，不看文档回答并录音：

1. 请求从浏览器到数据库经过了什么？
2. 哪个组件拥有什么数据？
3. 最危险的三个故障窗口是什么？
4. 为什么使用当前方案而不是一个替代方案？
5. 当前性能瓶颈来自哪里，证据是什么？
6. 当前有哪些已知限制？

答不清楚的内容进入下一周学习 backlog，而不是通过背诵简历话术掩盖。

