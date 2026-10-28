# 客户端 Agent 功能验收归档

代码打包提交：`71ac917`；后端租约提交：`eaef895`。本分支在 `fc880d2` 上只增加测试证据，不修改业务代码。
所有验证执行于提交前工作区；阶段一、文件锁、业务工具、Office 完整改写和最后完善均保留各自原始记录，不把旧记录描述为最终代码重测。

## 最终结论

- 前端 179 项、Core 文件锁/发布相关 27 项通过；最终生产构建通过。
- 最终真实旅程 `ccw_agentfile_330a37314c81`：16 组全通过，未压测，无清理失败。
- 真实模型自然语言任务完成 MD、DOCX、XLSX 的取锁、下载、客户端修改与上传原文件；另一个账号下载核对、原件备份、租约释放均通过。
- TXT/CSV、权限拒绝、版本冲突、取消、失锁、创建空间/文档/目录、邀请接受、移动/重命名均有功能覆盖。
- 新增单元回归覆盖不确定保存中止整个 Agent、CSV 格式校验、BOM/CRLF 原件与草稿一致。
- 初次构建的测试代码 findLast 与 TypeScript lib 不兼容已修正；失败与最终成功构建日志都保留。
- DOCX 不保留复杂排版，XLSX 不计算公式，Yjs 不走附件覆盖；本旅程关闭聊天投递，邀请只验记录与接受闭环。

## 所有运行

| 运行 | 结果 | 完成场景 | 失败类型 |
| --- | --- | --- | --- |
| `ccw_agent_14925a7d509d` | 失败 | 0 | TimeoutError |
| `ccw_agent_1858db7fd2d3` | 通过 | 3 | — |
| `ccw_agent_531ad5f392db` | 通过 | 3 | — |
| `ccw_agent_c642f01fe948` | 失败 | 0 | TimeoutError |
| `ccw_agentfile_013562f2a4aa` | 失败 | 4 | TimeoutError |
| `ccw_agentfile_330a37314c81` | 通过 | 16 | — |
| `ccw_agentfile_3bd1ef13be14` | 通过 | 16 | — |
| `ccw_agentfile_3d487ebf0313` | 失败 | 8 | AssertionError |
| `ccw_agentfile_a9a3a0784764` | 通过 | 9 | — |
| `ccw_agentfile_bd731f155788` | 通过 | 12 | — |
| `ccw_agentfile_f99879230625` | 失败 | 4 | Error |
| `ccw_edit_5339400b226a` | 通过 | 8 | — |

## 证据

共 60 份 evidence 文件，包含 19 张截图。逐文件字节数与 SHA-256 见 [manifest.json](manifest.json)。局部 .gitattributes 禁用换行转换，保留原始字节。
日志和截图直接复制，真实模型密钥与 JWT 扫描未发现匹配；未包含 .secrets、数据库、依赖目录或构建包。早期失败和未执行场景未计入通过数字。

最终运行：[报告](evidence/browser/ccw_agentfile_330a37314c81/report.json)、[截图](evidence/browser/ccw_agentfile_330a37314c81/agent-business-tools.png)。
复跑说明：[Agent 功能验收](../../agent.md)。
