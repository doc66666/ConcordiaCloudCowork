# 轻量文件编辑与保存

2026-10-28 更新：普通 FILE 人工编辑已接入焦点租约。打开标签页不占用，内容区聚焦后申请 HUMAN 许可；保存按钮会临时申请许可，原 PUT 保存接口增加必需的 `leaseToken`。Agent 独占期间无法编辑或覆盖原文件；详见[文件编辑许可与 Agent 保存](agent-file-editing.md)。

本模块编辑文件树中 `type=FILE` 的上传附件。原有 `type=DOCUMENT` 的 Yjs 实时协作编辑器继续独立工作。附件采用“加载 → 本地编辑 → 手动保存”，多人同时保存通过版本冲突保护，不进行逐字符合并。

## 用户如何使用

1. 上传文件，或打开空间里已有的附件。
2. 点击文件名，在右侧标签页编辑。VIEWER 只能查看。
3. TXT、MD、CSV 点击“保存”。DOCX、XLSX 首次点击“另存编辑副本”，保留上传原件，后续保存更新这个副本。
4. 保存成功才清除“未保存”状态。可随时“下载当前内容”，导出尚未保存的修改。
5. 发生版本冲突时，不覆盖服务器内容，不清除当前输入。先下载当前修改，再重新加载比较。

首次另存副本的设计是为了明确 Office 转换的边界：我们提供基本编辑能力，不承诺 Office 格式无损往返。重新打开 XLSX/DOCX 标签页会再次默认另存副本；同一编辑会话连续保存更新当前副本。

## 支持范围

| 格式 | 可编辑内容 | 边界 |
| --- | --- | --- |
| TXT | CodeMirror 行号、文本输入、撤销重做 | UTF-8，最多 2 MiB；保留原 UTF-8 BOM 和 CRLF 换行习惯，不转换 GBK |
| MD / Markdown | 源码编辑、并排 Markdown 预览 | 同 TXT；不执行 HTML，不加载远程图片；无富文本与源码双向切换 |
| CSV | 单元格、追加/删除末行末列、多单元格粘贴 | 逗号分隔；按文本保留前导零，保存为 UTF-8 BOM；最多 500 行 × 50 列 |
| XLSX | 多工作表切换、单元格编辑、追加末行末列、多单元格粘贴 | 最多 5 MiB、10 张表、每表 500 行 × 50 列；已有数字单元格保持数字类型；公式、日期、合并区从属单元格只读；公式不重算；含公式时禁止删行列 |
| DOCX | 正文、标题、粗体、斜体、下划线、列表、简单表格、撤销重做 | 最多 5 MiB；不保留图片、分页、页眉页脚、批注、修订和复杂排版 |

XLSX 保留 ExcelJS 支持的工作簿数据和部分样式，不保证图表、透视表等高级对象完整。粘贴进来的新单元格按文本处理。DOC、XLS、PPT 不包含在此次编辑范围内；其他类型继续走原预览/下载逻辑。

XLSX/DOCX 共用 OOXML ZIP 大小检查：最多 3000 个条目、声明的解压内容最多 32 MiB。超过范围明确拒绝，不截断后再保存。服务器单次文件保存上限仍为 10 MiB。

## 前端实现与依赖

- `FileBrowser.tsx` 按扩展名选择编辑器，保留文件树、标签页、权限及未保存提醒。
- `file-editing/FileEditor.tsx` 负责加载、版本、dirty 状态、导出和统一保存；首次 Office 另存复用已有上传接口。
- `CodeEditor.tsx` 复用 CodeMirror，MD 预览使用 React Markdown。
- `SheetEditor.tsx` 只实现小表格 UI，复用 ExcelJS 工作簿读写，Papa Parse 处理 CSV 的引号、逗号及换行，避免自己用 `split(',')` 破坏字段。
- `RichEditor.tsx` 使用 Tiptap + StarterKit + TableKit；Mammoth 将 DOCX 转成正文 HTML，DOMPurify 做白名单过滤，`docx` 将编辑器 JSON 导出为真正的 DOCX。
- `formats.ts` 集中格式导入、导出和容量边界。格式库按需加载；不需要部署 Office 文档服务。

不同文件格式最终都生成浏览器 Blob，通过同一套 HTTP 文件保存接口提交。服务器不解析 Office，不需要增加 POI，也没有新增数据库表。

## HTTP 合约

所有路径以 `/api/v1` 开头，均要求 Bearer 登录令牌。

```http
GET /workspaces/{workspaceId}/files/{nodeId}
```

返回 `ApiResponse<DocumentNode>`，包含文件名、父目录、节点 ID、`rowVersion` 等现有字段。

```http
GET /workspaces/{workspaceId}/files/{nodeId}/content?rowVersion=3
```

返回原始字节。编辑器必须带版本：服务端在一次联查中取得版本和对象 key，避免把新字节误配到旧版本。普通下载可省略版本。

```http
PUT /workspaces/{workspaceId}/files/{nodeId}/content?rowVersion=3
Content-Type: multipart/form-data

file=<完整文件字节>
```

成功 HTTP 200，返回 `ApiResponse<DocumentNode>`，`rowVersion` 增加 1。接口更新原节点，名称和父目录不变；空文件允许保存。另存副本使用既有 `POST /workspaces/{workspaceId}/files`，成功 HTTP 201。

重要错误：409 `DOCUMENT_VERSION_CONFLICT`；403 `WORKSPACE_FORBIDDEN`；不存在或不可见按现有 404 规则处理。移动、重命名也会改变节点版本，因此可能产生保守的保存冲突。

## 保存事务如何保护数据

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant C as Core
    participant S as 对象存储
    participant P as PostgreSQL
    B->>C: PUT 完整文件 + 已加载版本
    C->>P: 校验当前成员权限、节点版本；记录新对象回收任务
    C->>S: 上传到新的随机对象 key
    C->>C: 获取已有空间树锁
    C->>P: 短事务：复查权限、版本 CAS、替换 key、登记旧对象回收
    P-->>C: 提交
    C->>C: 刷新节点引用缓存、释放树锁
    C-->>B: 新版本节点
    Note over C,P: 后台延迟回收旧对象；失败上传由持久回收表处理
```

关键 CAS SQL 是 `UPDATE document_node SET row_version=row_version+1 WHERE id=? AND workspace_id=? AND type='FILE' AND row_version=?`。更新行数必须等于 1，否则事务回滚。即使另一请求抢先保存，也不会悄悄覆盖。

慢上传发生在数据库事务和空间树锁之外。文件上传成功后才改变可见元数据。新对象预登记在 `file_cleanup`；发布元数据时同一事务移除新对象的回收记录，并把旧 key 放入延迟 1 小时回收队列，给已开始的下载留出时间。

不在异常 catch 中立即删除新对象，因为“提交响应丢失”不能证明数据库没有提交。清理决策由持久回收记录决定。网络超时后的浏览器仍保留草稿，提示先下载备份再核对服务器。接口没有请求幂等 ID，另存副本时如结果不确定，盲目重试可能产生额外副本。

这些附件草稿目前保留在当前页面内存；关闭标签会提醒，浏览器崩溃后的恢复没有实现。附件编辑也没有加入 Yjs 的实时光标与多人自动合并。需要实时共同编辑时继续使用空间中的协作文档。

## 功能验收

不运行压测。单元测试覆盖格式往返、保存状态和事务分支；真实功能脚本覆盖 PostgreSQL + Redis + S3 + Core + 浏览器编辑器，详见 [文件编辑功能测试](testing/file-editing.md)。
