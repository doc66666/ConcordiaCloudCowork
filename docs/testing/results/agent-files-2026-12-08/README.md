# Agent 文件操作、浮窗和跨会话记忆验收

日期：2026-12-08。源码：[`374b151605671bb8f565bbc0115249f81d45512d`](https://github.com/doc66666/ConcordiaCloudCowork/commit/374b151605671bb8f565bbc0115249f81d45512d)。保留原有历史；报告与截图只存本测试分支。

## 结论与范围

| 层次 | 结果 | 证据 |
| --- | --- | --- |
| 前端单元/组件 | 247 通过，0 失败 | [Vitest JSON](logs/agent-files-unit.json) |
| 前端生产构建 | 通过；保留已有大包体积警告 | [构建日志](logs/agent-files-build.log) |
| Java 定向测试 | 37 通过，0 失败/错误/跳过 | [套件汇总](logs/java-summary.json)、同目录 Surefire XML |
| 真实 Redis | 22 项通过，使用随机隔离 key，结束清理自己的 key | [记录](deployment/redis-checks.log) |
| 云端双浏览器业务 | 7 组通过，页面异常与模型协议异常均为 0 | [报告](browser/report.json)、[运行日志](logs/agent-files-browser-run.log) |
| 部署与发现 | HTTPS 端点健康；Core、Collaboration 各 1 个 Nacos 健康实例；无 OOM；产物哈希一致 | [部署回执](deployment/receipt.json)、[清单](deployment/release-manifest.json) |

没有压测。浏览器实际操作了已部署的前端、LangGraph、Core、Collaboration、Redis、PostgreSQL、对象存储及 WebSocket/Yjs 链路。模型接口使用 Playwright 拦截并返回确定性的流式工具调用，不消耗真实模型额度；**不代表已验证外部模型在自然对话中一定选择正确工具或不再产生错误解释**。

创建两个随机验收账号和独立验收空间；最后归档本轮空间，未触碰用户原有的 test.cpp 或其他业务文件。测试账号及已归档的验收数据保留，不执行数据库硬清理。

## 7 组业务场景

1. 只打开实时文档标签不持锁；内容区获得焦点申请人工许可，失焦释放。
2. Agent 在浏览器生成 hello.cpp 和非文本真实字节并上传，下载核对实际内容。
3. 人工焦点阻止 Agent 获取独占锁；Agent 锁阻止新的人工许可。编辑已有 DOCUMENT 类型 test.cpp，保持文档类型和 ID，第二浏览器收到相同 Yjs 内容。
4. 编辑 FILE 类型的 .cpp；生成并检查真实 DOCX 包；创建文件夹、移动、重命名、精确删除本轮测试附件。
5. 标题栏拖动、右下角缩放；对话与设置分离。
6. 模型配置在新会话及组件重新打开后保留。只读取另一会话第一条完整消息，后面仍有未读记录时即可选入原文引用；下一轮模型请求实际包含原文和来源 ID。
7. 390×844 移动视口下浮窗范围、记忆页和设置页可用。

## 跨会话记忆的修复依据

旧上下文中用“历史读取结果不重复展开”替换旧轮次的读取正文，模型错误地将其解释为当前工具经常失败。现在明确返回 `historical_read_receipt` / `previously_returned` 索引；当轮读取仍提供原文，不改 IndexedDB 原始历史。

还修复了选择少数引用后将所有读取页一并隐藏的问题：只有整页消息都已被原文引用覆盖时才折叠该页，未选消息仍可供模型判断。单元测试覆盖此行为。

选择规则是“被选消息已完整读取”，无需读完整个来源会话。用户在“会话与记忆”勾选可读来源，不存在此前模型臆测的 @ 入口。用户已经要求筛选加入上下文时，提示词不再要求模型重复索取确认。历史助手的推断也不再被视作当前工具能力事实。

## 截图

- [代码创建与回复](browser/01-chat-code.png)
- [Agent 保存实时文档](browser/02-agent-yjs-save.png)
- [另一协作者同步结果](browser/03-second-collaborator.png)
- [可拖动缩放的对话窗口](browser/04-floating-chat.png)
- [独立设置页](browser/05-separate-settings.png)
- [会话与记忆](browser/06-session-memory.png)
- [跨会话原文引用](browser/07-memory-reference.png)
- [移动端对话](browser/08-mobile-chat.png)
- [移动端设置](browser/09-mobile-settings.png)

## 验收中发现并解决的问题

- 首次新版本启动时，Core 新增服务注入了 Jackson 2 ObjectMapper，而当前 Spring Boot 使用 Jackson 3。健康检查失败后自动恢复旧版本；`ff74f22` 修正类型并重新构建，随后启动成功。
- 首次浏览器脚本等待了页面不展示的“正文同步完成”，实际状态文案为“已保存到云端”。修正选择器后 7 组通过，不将该脚本问题记为产品同步失败。
- 截图发现设置页沿用旧滚动位置、缩小窗口后最新回复可能移出可视区域。`374b151` 修复，重新完成 247 项前端测试、构建和 7 组云端浏览器验收；本目录只收录最终截图。

## 部署记录

部署前已有完整备份（私有服务器目录保留，不进入 Git）。无数据库迁移，Nacos、RocketMQ 等既有组件保持原架构。

当前 release 为 `374b15160567`。最终一次仅更新前端，Java 容器仍挂载 `ff74f22034f9` 中完全相同的 JAR；已逐文件核对其 SHA-256 与当前 release 清单一致。配置中的下一次启动路径指向新 release。部署回执说明了初次失败、回滚及后续修复，未隐去失败过程。

## 复现入口与限制

前端：`npm test`、`npm run build`。Java：项目 Maven wrapper 的定向测试。Redis：根目录 `scripts/test-document-edit-redis.py`，参数见脚本，需要指定隔离测试所用服务凭据。浏览器：`frontend/web/scripts/agent-files-browser.mjs`，设置 `AGENT_READ_BASE_URL`、`PLAYWRIGHT_MODULE`、`AGENT_CHROMIUM`、`TEST_SOURCE_COMMIT` 后运行。

整篇文本编辑限 64 KiB / 32000 字符；通用上传上限 10 MiB，编辑附件上限 5 MiB。DOCX 仅基础正文、XLSX 不重新计算公式。任意后缀上传不等于会执行生成代码或支持任意原生二进制格式的结构化编辑。

`SHA256SUMS` 覆盖本目录其余文件；`.gitattributes` 禁止文本换行转换以保留原始证据字节。
