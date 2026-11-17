# 跨会话记忆：真实客户浏览器验收

2026-11-17，测试运行 `b56b83136e0e`。使用完整应用页面、真实 Core/PostgreSQL/Redis 和真实 `deepseek-flash`。没有注入假用户、没有用 fixture 替换模型响应，没有压测。

## 结论

6 组检查全部通过，5 次用户任务总共 **8 次真实模型请求**，其中 1 次是上下文整理。未发现需要修改业务代码的问题。整个隔离环境启动、用户旅程及清理约 37 秒；这是单次功能验收耗时，不代表并发性能。

模型从来源会话读取到随机项目代号 **BEACON-B56B83**、负责人“阿青”、7 MiB 限制和用户约定，正确生成清单；没有选择另一个独立用户消息中的午餐闲聊。引用记录保存了来源会话 ID、来源任务、原用户消息 ID、作者角色和逐字原文。刷新后不重复读取来源仍能回答；真实模型压缩后把必要引用保留为 `original`，原文未改写。

## 实际用户流程

| 步骤 | 检查结果 | 模型请求 |
|---|---|---|
| 页面注册、登录、创建协作空间 | 真实账号、JWT/刷新会话和空间接口工作正常 | 0 |
| 会话 A：记录交付约定 | 原始用户消息落入 IndexedDB | 1 |
| 会话 A：另记无关午餐讨论 | 与项目约定分开存为另一轮消息 | 1 |
| 会话 B：勾选 A，要求生成交付清单并保留原始约定 | 模型自主调用 read_session_history、select_session_context，再输出清单；无关消息未选入 | 3 |
| 刷新并恢复登录，继续会话 B | 历史与引用恢复，API Key 重新填写；无需工具读取即可回答 | 1 |
| 勾选整理历史，继续同一交付任务 | 真实模型整理后保留必要原文与来源，继续正确回答 | 2 |
| 检查存储与页面异常 | API Key/JWT 未进入 Agent 存储；无 pageerror | 0 |

交付清单生成约 3.70 秒，刷新后的追问约 1.11 秒，压缩加回答约 2.64 秒。只有这次少量测试样本，不作服务延迟承诺。供应商响应未提供完整 usage，不能据此给出精确 token 数或费用。

## 原始证据

- [完整报告：提示词、回答、请求计数、时间和检查结果](evidence/report.json)
- [会话 A 原始消息](evidence/source-history.json)
- [会话 B 工具调用及选择后的引用](evidence/selected-history.json)
- [压缩后的摘要、引用状态和完整原文](evidence/after-compaction.json)
- [Core 日志](evidence/core.log)、[Vite 日志](evidence/vite.log)

截图来自真实测试页面；模型配置折叠，截图保留原始凭据遮罩，未对业务结果进行图像修改。

| 截图 | 内容 |
|---|---|
| [01](evidence/01-source-session.png) | 来源会话记录 |
| [02](evidence/02-source-reference.png) | 另一个会话引用的原文与来源 |
| [03](evidence/03-cross-session-answer.png) | 根据原文生成的交付清单 |
| [04](evidence/04-restored-follow-up.png) | 刷新恢复后的追问结果 |
| [05](evidence/05-after-compaction-answer.png) | 真实压缩后的回答 |
| [06](evidence/06-retention-status.png) | 摘要与引用保留状态 |

## 版本、成本约束与边界

- 被测应用版本：`414c7447a8c910ae6473143ac63ee5a8616a0fca`；[可复跑脚本版本](https://github.com/doc66666/ConcordiaCloudCowork/blob/9b5dd404f8b97cbb7d6513f3b76af5b35b4e07a5/frontend/web/scripts/agent-memory-real.mjs)。脚本提交前后应用源码无变化。
- 复跑方法见[记忆系统说明](https://github.com/doc66666/ConcordiaCloudCowork/blob/9b5dd404f8b97cbb7d6513f3b76af5b35b4e07a5/docs/agent-memory.md)，命令为 `npm run test:agent-memory-real`。配置密钥继续放在 Git 忽略的文件中，不归档。
- 合成测试账号与合成材料；源/目标会话的任务通过正常界面提交，工具结果来自真正的客户端执行。只读脚本检查用于采集证据，不用于注入历史或伪造模型输出。
- 独立 PG 测试数据库、96 MiB Redis 容器、Java 堆上限 320 MiB。完成后专用数据库、容器与临时进程清理；共享基础设施不删除。
- 正常旅程仅 8 次模型请求；脚本最多放行 14 次。未执行文件写入、邀请发送等无关付费或业务动作。
- 本次验证单账号、两个会话、一个真实模型；压缩验证的是保留必要引用。摘要/移出两种分支另有此前可控测试覆盖，不把它们冒充本轮真实模型结果。
- [SHA256SUMS.json](SHA256SUMS.json) 记录每个归档文件的 SHA-256（清单自身除外）。原始日志、JSON 与截图按字节保存。旧模拟验收分支和历史全部保留。
