# 文件基础编辑与版本化保存：功能验收归档

代码打包提交：`2e2d2682fa2d661b613a966a862c571994b97a6a`。本分支只在该提交上增加测试证据，不修改业务代码。
验证执行于提交前工作区；本次仅归档，不重跑测试或压测，不声称对新 SHA 重新验收。

## 最终结论

- 前端 18 个测试文件、92 项测试；Core FileService 11 项测试；类型检查及生产构建通过。
- 最终真实功能运行 `ccw_edit_75e2dafa2503`：8 组场景全部通过，无清理错误。使用真实 Core、PostgreSQL、Redis、S3 与 headless Edge。
- MD/TXT、CSV/XLSX、DOCX 编辑保存与重开；Office 原件保留和连续更新副本；版本冲突保留草稿；VIEWER 只读；空文件保存和旧对象回收登记均已覆盖。
- 实际浏览器挂载生产 FileEditor / FileBrowser 组件，使用简化宿主页；不是完整登录、聊天、Yjs 用户旅程，也不是 Office 完整兼容性认证。

## 所有运行记录

| 运行 | 结果 | 完成场景数 | 停止原因 |
| --- | --- | --- | --- |
| `ccw_edit_492bcd48e05c` | 失败 | 6 | AssertionError [ERR_ASSERTION]: Expected values to be strictly equal: |
| `ccw_edit_51b515cc7def` | 失败 | 5 | AssertionError [ERR_ASSERTION]: The input did not match the regular expression /<h1>已编辑-document.docx<\/h1>/. Input: |
| `ccw_edit_75e2dafa2503` | 通过 | 8 | 无 |
| `ccw_edit_82de535bc426` | 失败 | 6 | locator.click: Timeout 30000ms exceeded. |
| `ccw_edit_d64822236209` | 通过 | 8 | 无 |
| `ccw_edit_e8f8c5849843` | 失败 | 1 | page.evaluate: TypeError: Failed to resolve module specifier 'react' |

失败记录和当时截图原样保留，不把未执行场景算通过。最终截图在 [最终运行目录](evidence/browser/ccw_edit_75e2dafa2503/)。

## 证据与复现

本目录共 51 份 evidence 文件（包含 26 张截图），逐文件字节数和 SHA-256 见 [manifest.json](manifest.json)。`.gitattributes` 禁止文本换行转换，保持证据字节一致。
浏览器运行的 JSON、日志、生成宿主页、截图直接复制原文件。Core 保留原 Surefire 文本报告；前端测试和构建的数字来自上次工具输出，另存为注明来源的摘要，未冒充原始日志。没有归档密钥、数据库、依赖目录或构建包。

复跑步骤与边界见 [功能测试说明](../../file-editing.md)；产品使用与实现见 [文件编辑说明](../../../file-editing.md)。
