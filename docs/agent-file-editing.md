# 客户端 Agent 文件编辑：焦点许可、独占租约与保存闭环

> 本篇保留第二阶段的实现与验收记录。当前已增加 write_file 完整正文改写、DOCX 基础正文和 XLSX 单元格编辑，旧文中的 Office 排除说明仅代表当时阶段；最新能力、执行预算和限制见[业务工具说明](agent-business-tools.md)。

本轮在 [Agent 接入验证](agent-phase-1.md) 的基础上接通普通文件的“取锁 → 下载 → 客户端修改 → 上传保存”。Agent 循环和本地草稿仍运行在浏览器；模型请求直达用户配置的供应商，业务请求继续使用当前登录账号和原有 Core API。

这里的文件锁保护 **普通 `type=FILE` 文件**，不把 Yjs `type=DOCUMENT` 的在线状态列表当锁。本阶段没有改造 Yjs 的原子增量追加协议，也没有让 Agent 整文件覆盖实时协作文档。

## 1. 能做什么，以及如何使用

1. 启动已升级的 Core、PostgreSQL、Redis、S3 文件存储和前端；Core 会执行新增 V009 迁移。
2. 上传一个普通 `readme.md`、`note.txt` 或 `data.csv`，选择其所在空间。
3. 打开“空间助手”，填写模型地址、模型名称和自己的 API Key。
4. 输入明确任务，例如：`请将 readme.md 中唯一出现的“项目草稿”改成“项目说明”，保存文件，并简要告诉我改了哪里。`
5. 工具记录应按顺序出现 `open_file_for_edit`、`replace_file_text`、`save_file`。只有保存工具返回 `saved=true`，才确认文件已保存。
6. 可在已有文件标签中重新加载、下载，或用另一个账号打开文件核对结果。

普通文件的读取和编辑依旧受服务端空间权限控制，Agent 不使用管理员身份。VIEWER 能阅读文件，但不能取得编辑许可或保存；模型不能通过工具参数指定别的用户身份。

| 场景 | 当前行为 |
| --- | --- |
| 普通 MD / Markdown / TXT / CSV | Agent 可获取独占许可，读取完整文本，精确替换后保存 |
| Agent 文本上限 | 文件不超过 64 KiB，同时不超过 32000 个 JavaScript 字符单位；超限拒绝，不截断 |
| 编码 | 只支持 UTF-8；服务器保存保留检测到的 UTF-8 BOM 和 CRLF 风格 |
| CSV | 按文本精确替换，不是表格语义 Agent；不会自动推断列类型、重算公式或保证任意文本替换后的 CSV 结构 |
| XLSX / DOCX | 现有人工基础编辑保留，并接入人工编辑许可；Agent 暂不解析或修改这些二进制格式 |
| Yjs DOCUMENT | 继续原有实时协作；Agent 返回不支持，不走普通文件 PUT |
| PDF / 图片等 | 沿用已有查看/下载能力，Agent 不编辑 |
| 一次 Agent 任务 | 只编辑一个文件，成功保存后立即释放许可；继续编辑需新任务 |
| 本地修改 | 浏览器内存中的文本和 Blob，不启动本地守护程序，不开放任意磁盘或脚本执行 |

模型可见读取的正文，正文会发送至用户配置的模型供应商。密钥、业务 JWT 和文件锁 token 不作为工具结果发送给模型。

## 2. “有人操作”具体指什么

**打开标签页本身不申请人工许可。** 文件编辑区真正获得焦点后才申请 `HUMAN` 许可：代码/文本输入区、富文本正文或表格单元格。焦点不等于用户不断敲键盘；用户把插入光标留在编辑区域，即属于活跃编辑。

`useFileEditLease` 监听编辑区的 `focusin` / `focusout`，并结合窗口焦点、页面可见性和当前激活文件标签判断是否活跃。失焦、切换文件、切到其他业务页面、页面隐藏或卸载时释放。请求已经发出但失焦了，会等成功结果返回后释放对应 token，避免“申请成功但前端不知道要清理哪把锁”。异常断线无法完成释放时，由短租约到期回收。

编辑器尚未取得许可时先以只读方式呈现，但编辑区仍可聚焦申请；取得许可后才允许修改。Agent 已占锁时，人工申请返回 `FILE_EDIT_BUSY`，保留现有本地内容并提示稍后点击编辑区重试。

| 已存在的有效许可 | 新 HUMAN | 新 AGENT |
| --- | --- | --- |
| 无 | 允许 | 允许 |
| 一个或多个 HUMAN | 允许 | 拒绝 |
| AGENT | 拒绝 | 拒绝 |

同一用户的两个标签页也参与竞争，不能仅因为 `userId` 相同就放行。每个编辑实例/Agent 任务有独立 `clientId`。同一用户、文件、clientId、模式重复申请属于幂等重试，仍有效时续约原 token；新任务不能复用上一任务的身份来绕过互斥。

人工保存有一个必要的短暂例外：点击“保存”按钮会把焦点从正文移开，但保存仍是文件操作。`withLease` 在转换和上传期间持有/临时申请 HUMAN 许可，防止按钮失焦后 Agent 抢先修改。它不会因为“标签页还开着”持续持锁；保存结束且正文未聚焦时释放。

## 3. 为什么租约放在 PostgreSQL

普通文件的最终可见版本由 PostgreSQL 中的节点版本和 `file_object.object_key` 决定。若先在 Redis 查“锁还有效”，再单独更新 PG，就会留下一个窗口：检查通过后旧锁过期、新任务取锁，旧请求仍继续写 PG。

当前实现把**租约裁决和最终文件发布放在同一个 PostgreSQL 事务边界**。各 Core 实例都先锁住同一个文件节点行：

```sql
SELECT id
FROM core.document_node
WHERE workspace_id = :workspaceId AND id = :nodeId AND type = 'FILE'
FOR UPDATE;
```

这不是从开始调用模型起一直占住数据库事务。行锁只保护申请、续约、释放和最终发布这些短操作；模型生成、文件下载和 S3 上传都在短事务外进行。长时间的占用资格由租约表的一行表示，而不是由一个数据库连接一直保持锁。

每一次申请/释放/最终发布都经过同一个行锁，新持有者的申请不可能穿过旧持有者的发布事务。最终 CAS 还会检查 token、当前用户和数据库时间：

```sql
UPDATE core.document_node
SET row_version = row_version + 1, updated_at = now()
WHERE workspace_id = :workspaceId AND id = :nodeId
  AND type = 'FILE' AND row_version = :downloadedVersion
  AND EXISTS (
      SELECT 1 FROM core.file_edit_lease l
      WHERE l.node_id = :nodeId AND l.user_id = :currentUserId
        AND l.token = CAST(:leaseToken AS uuid)
        AND l.expires_at > clock_timestamp()
  );
```

token 是每次新申请生成的随机 UUID。这里**没有额外增加 fencing epoch**：所有租约更替与文件发布已经由同一权威 PG 行锁串行化，发布端检查的又是当前存在的精确 token。旧 token 已释放/过期后，即使旧上传后来才完成，也不能越过最终校验。若将来拆成独立存储裁决或改变这条事务边界，就必须重新审视 fencing，不能直接照搬结论。

`rowVersion` 仍然必需。锁防止当前互斥规则被违反，版本检查防止基于旧内容的保存覆盖服务器新版本。两者保护不同的问题。

现有 Redis/Redisson 空间树锁保留，用于协调文件树结构操作；本次没有新建 Redis 文件锁 key，也没有用前端光标缓存替代最终保存校验。普通附件不是每个按键都访问 PG：焦点改变、续约、申请和保存才访问这些接口。

## 4. 租约表的每个字段

迁移：[`V009__file_edit_leases.sql`](../backend/services/core-service/src/main/resources/db/migration/V009__file_edit_leases.sql)。表名：`core.file_edit_lease`。

| 字段 | 类型 | 作用 |
| --- | --- | --- |
| `token` | UUID，主键 | 当前许可的随机持有者凭据；返回给申请方，不返回给其他编辑者或模型 |
| `node_id` | BIGINT | 对应普通文件节点，删除节点时外键级联清理租约 |
| `user_id` | BIGINT | 当前登录用户，申请方不能自行指定；释放和保存也核对它 |
| `client_id` | UUID | 区分同一用户的标签页/任务；不是用户 ID，也不是浏览器长期设备 ID |
| `mode` | HUMAN / AGENT | HUMAN 共享人工许可，AGENT 独占许可 |
| `expires_at` | TIMESTAMPTZ | PG 计算的到期时间，以 `clock_timestamp()` 判定有效性 |

`(node_id,user_id,client_id,mode)` 有唯一约束，用于识别同一客户端的重复申请。`(node_id,expires_at)` 索引支持按文件检查有效租约。过期行在该文件下次新申请时清理；是否有效始终看数据库时间，不依赖过期行是否已经物理删除。

默认租期 30 秒，配置项 `app.files.edit-lease-seconds`，环境变量 `FILE_EDIT_LEASE_SECONDS`，有效范围 3～120 秒。前端按剩余时间的大约三分之一、最长 10 秒安排续约，且检查本地截止时间以暂停 UI；**最终能否发布仍由 PG 决定**，浏览器时钟不能授予额外权限。

续约只更新尚未过期、文件/用户/token 全匹配的行。过期 token 不可复活；要重新申请新许可。释放只删除同一用户的匹配 token，返回幂等成功；权限已被撤销或文件已删除时也允许安全清理。旧请求不能释放另一用户或新任务的 token。

租约 mapper 的时间敏感查询禁用缓存并刷新 MyBatis 本地查询缓存，避免同一事务内重复检查时复用已经过时的 `isValid=true`。

## 5. 端到端的数据流

```mermaid
sequenceDiagram
    actor U as 用户
    participant B as 浏览器 Agent / 本地草稿
    participant M as 模型服务
    participant C as Core
    participant P as PostgreSQL
    participant S as 私有 S3
    U->>B: 明确修改一个普通文件
    B->>M: 任务及可用工具
    M-->>B: open_file_for_edit(nodeId)
    B->>C: POST edit-lease，当前登录身份
    C->>P: 短事务：锁节点→检查活跃租约→写 AGENT token
    P-->>C: token / expiresAt
    C-->>B: 许可
    B->>C: GET 元数据和带 rowVersion 的正文
    C->>S: 读取当前 object_key
    S-->>B: 经 Core 返回文件字节
    B->>M: 文本内容（不含 token）
    M-->>B: replace_file_text(oldText,newText)
    B->>B: 精确唯一匹配，只修改内存草稿
    loop 等待模型期间租约有效
        B->>C: PUT edit-lease 续约
        C->>P: 短事务锁节点并核对 token/expiry
    end
    M-->>B: save_file()
    B->>C: PUT content，Blob + rowVersion + leaseToken
    C->>P: 初次验权/版本/token；插入暂存回收记录
    C->>S: 上传新 UUID 对象，不持有 PG 事务
    C->>P: 短事务：锁节点→重验权/token/expiry→版本 CAS→换对象key→旧对象回收
    P-->>C: 提交成功
    C-->>B: 新 DocumentNode / rowVersion
    B->>C: DELETE edit-lease，释放独占许可
    B-->>U: 保存确认，刷新当前文件信息
```

三个新 Agent 工具在 [`fileTools.ts`](../frontend/web/src/agent/fileTools.ts) 中：

- `open_file_for_edit({nodeId})`：先取许可，再读元数据、带版本下载；验证类型、大小、UTF-8 编码。失败时释放已知 token。一次任务只打开一个文件。
- `replace_file_text({oldText,newText})`：只修改本地字符串；`oldText` 必须唯一且精确匹配。匹配零次或多次拒绝；空 `oldText` 只用于空文件。不存在“找不到就大致猜一个位置”的后备逻辑。
- `save_file({})`：保留原 BOM/CRLF 规则生成 Blob，复用原 multipart PUT；保存开始前把草稿标记为结果待确认。确认成功后立即释放锁，不等模型写完总结。

文件工具通过 `busy` 避免同一任务并行执行文件修改。运行时所有工具合计最多 10 次、图步骤上限 24、每次模型输出最多 2048 tokens、任务总时限 2 分钟；保存不自动重试。文件正文是数据，工具不给模型通用 HTTP、执行代码、删除、重命名或管理成员的能力。

## 6. S3 与数据库不是一个事务，如何避免丢文件

保存沿用 `FileServiceImpl.replace` 的“暂存新对象 → 短事务切换引用”方式：

1. 上传前检查编辑权限、当前版本和租约 token，尽早拒绝无效操作。
2. 给新 UUID 对象插入 `file_cleanup` 暂存回收记录，再执行 S3 PUT；这一步不占 PG 行锁和事务。
3. 完成上传后取原空间树锁，进入短事务并锁定文件节点；重新验权和租约，并用带有效期条件的 SQL 做版本 CAS。
4. 在同一事务内取消新对象暂存回收、替换 `file_object.object_key`、登记旧对象延迟回收、更新节点缓存。
5. 事务成功后返回新版本。失败则新对象仍有回收记录，旧可见对象没有被替换。

假设 Agent A 上传较慢，期间 A 的许可过期、Agent B 获得新许可并保存。A 最后回来会在 PG 最终校验处失败，即使 A 的新对象已经上传到 S3，也只是待回收的孤儿对象，不会变成当前文件。

不能在 catch 中看到错误就立即删除新对象：数据库提交可能成功、只是回执丢失。是否回收由持久的 `file_cleanup` 状态决定。对象 key 永不复用；这沿用已有保存/删除机制，没有为了 Agent 再建一套上传接口。

## 7. 不能通过重命名、移动或删父目录绕过锁

`DocumentServiceImpl` 的重命名、移动、删除在原有事务中调用 `requireNoAgentEditing`：先按稳定 ID 顺序锁住目标子树节点，再检查其中是否有尚未过期的 AGENT 租约。有则返回 `FILE_EDIT_BUSY`，不进行结构修改。

因此，文件本身被 Agent 锁定时，不能绕过它删除整个父目录或移动整个子树。节点行锁与租约申请使用同一张 `document_node` 表，避免“先查没锁、随后 Agent 才拿锁、目录操作仍继续”的窗口。没有持锁文件时，仍执行原有版本检查、路径更新和对象清理。

这项结构保护针对 AGENT 独占期。人工编辑之间仍使用已有版本冲突处理；人工许可不是无限期阻止管理员管理目录的承诺。无实际路径变化的移动可以按原业务返回当前节点。

## 8. 失败、未保存草稿和取消

普通人工编辑器允许多个 HUMAN 许可共存，并没有因此变成普通文件的实时合并系统。两个人从同一版本开始编辑，先保存的一方成功，后保存的一方收到版本冲突，保留本地内容。

一个重要场景：甲已经在本地修改但尚未保存，随后光标离开编辑区。按本次规则甲会释放人工许可，Agent 可以取锁。**Agent 读取的是服务器已保存版本，不会偷偷读取另一个标签页内存里的未保存草稿。** 若 Agent 保存了新版本，甲再保存旧草稿会遇到 `rowVersion` 冲突；界面保留草稿，要求先下载备份再重新加载比较。不能用锁把这两份内容自动合并。

| 情况 | 处理 |
| --- | --- |
| 人工焦点许可申请失败 | 暂停编辑，保留内容，提示重试或下载备份 |
| Agent 遇到人工活跃许可 | `FILE_EDIT_BUSY`，不下载并修改文件，不强制踢出人工编辑者 |
| 续约失败 / 租约过期 | 停止后续处理，不能继续上传；保留本地修改用于下载 |
| 保存返回版本冲突 | 不覆盖新版本，保留草稿；需要核对内容后重新执行 |
| 发送保存后断网、取消或超时 | 标记保存结果不确定，不自动再次上传；先检查服务器版本和内容 |
| 关闭/取消后释放请求失败 | 提示租约尚未确认释放，等待有效期到期；新申请仍由 PG 裁决 |
| 账号已切换 | 不用新账号释放旧账号的 token；旧许可通过过期回收 |

“停止”表示停止客户端继续执行，不等于撤回服务端已经收到或已提交的 PUT。API 返回 `saved=true` 才是本次调用的明确成功；请求中止后仅凭没有收到回复不能断言未保存。

面板显示“助手本地文件”，提供“下载助手草稿”。草稿在当前面板内存中，停止后仍可下载；开始下一任务或关闭/切换上下文之前要注意保存本地修改。草稿下载是用于恢复的 UTF-8 文本，采用内部统一 LF 文本表示；服务器正常保存的 BOM/CRLF 保留规则不要与恢复下载混淆。没有将这些草稿持久化到业务数据库或自动 IndexedDB 恢复。

## 9. HTTP 合约与示例

全部路径使用现有登录 Bearer JWT。示例 UUID/ID 仅为说明，需使用自己申请返回的 token。Agent 不直接看到或生成这些 HTTP 凭据。

### 9.1 申请许可

```http
POST /api/v1/workspaces/7/files/42/edit-lease
Authorization: Bearer <当前用户的JWT>
Content-Type: application/json

{"clientId":"11111111-1111-4111-8111-111111111111","mode":"AGENT"}
```

HTTP 200：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "token": "22222222-2222-4222-8222-222222222222",
    "nodeId": 42,
    "userId": 17,
    "clientId": "11111111-1111-4111-8111-111111111111",
    "mode": "AGENT",
    "expiresAt": "2026-10-28T05:00:30Z"
  }
}
```

人工聚焦使用同一路径，只把 `mode` 设为 `HUMAN`。节点必须属于路径中的空间且为 FILE，当前用户必须具备写权限。

### 9.2 续约、读取、保存、释放

```http
PUT /api/v1/workspaces/7/files/42/edit-lease
Authorization: Bearer <当前用户的JWT>
Content-Type: application/json

{"token":"22222222-2222-4222-8222-222222222222"}
```

续约成功 HTTP 200，返回同一 token 和新的 `expiresAt`。过期 token 返回 409，不重新创建租约。

```http
GET /api/v1/workspaces/7/files/42
Authorization: Bearer <当前用户的JWT>

GET /api/v1/workspaces/7/files/42/content?rowVersion=3
Authorization: Bearer <当前用户的JWT>
```

第一个 GET 返回 `ApiResponse<DocumentNode>`，取得 `rowVersion`；第二个返回文件流，不是 JSON。带版本下载可防止把新字节误配到旧版本。

```http
PUT /api/v1/workspaces/7/files/42/content?rowVersion=3&leaseToken=22222222-2222-4222-8222-222222222222
Authorization: Bearer <当前用户的JWT>
Content-Type: multipart/form-data; boundary=<由HTTP客户端生成>

file=<完整文件字节，保留文件名>
```

保存成功 HTTP 200，`data` 为新的 `DocumentNode`，`rowVersion` 增加。浏览器使用 `FormData` 时不要手写 Content-Type/boundary。新文件 POST 上传接口不变；对已有文件的 PUT 替换必须带许可。

```http
DELETE /api/v1/workspaces/7/files/42/edit-lease?token=22222222-2222-4222-8222-222222222222
Authorization: Bearer <当前用户的JWT>
```

释放返回 HTTP 200，`{"code":"OK","message":"success","data":true}`。重复释放、已删除的文件都可幂等返回；不会删除新任务的另一 token。

| 状态 / code | 含义 |
| --- | --- |
| 400 `INVALID_REQUEST` / `VALIDATION_ERROR` | 缺必需参数、UUID/模式格式或请求结构错误 |
| 401 | 当前业务登录未通过 |
| 403 `WORKSPACE_FORBIDDEN` | 当前用户只有只读角色 |
| 404 | 文件/空间不可见，或节点不是 FILE |
| 409 `FILE_EDIT_BUSY` | 活跃编辑/独占冲突，或目录操作包含 Agent 持锁文件 |
| 409 `FILE_EDIT_LEASE_LOST` | token 不属于当前用户/文件、已过期、已释放或已被替换 |
| 409 `DOCUMENT_VERSION_CONFLICT` | 下载版本已落后，不能覆盖 |
| 413 / 503 | 沿用文件大小上限/存储不可用等既有错误 |

## 10. 源码阅读顺序

1. [`fileTools.ts`](../frontend/web/src/agent/fileTools.ts)：先看三个工具，理解客户端拿锁、下载、修改、保存和清理的先后顺序。
2. [`FileEditLeaseController.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/file/controller/FileEditLeaseController.java)：看如何从 JWT 取用户，避免相信请求里的 `userId`。
3. [`FileEditLeaseServiceImpl.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/file/service/impl/FileEditLeaseServiceImpl.java) 与 [`FileEditLeaseMapper.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/file/mapper/FileEditLeaseMapper.java)：对照事务、node 行锁、幂等获取、冲突和过期查询。
4. [`useFileEditLease.ts`](../frontend/web/src/file-editing/useFileEditLease.ts)：看 focus/blur、迟到响应释放、续约、保存临时许可与组件清理；再看 [`FileEditor.tsx`](../frontend/web/src/file-editing/FileEditor.tsx) 的 `withLease` 保存调用。
5. [`FileServiceImpl.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/file/service/impl/FileServiceImpl.java) 的 `replace`，配合 [`FileMapper.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/file/mapper/FileMapper.java) 的 `advanceVersion`：看为什么上传前后要两次检查，以及为什么 S3 PUT 不在 PG 事务里。
6. [`DocumentServiceImpl.java`](../backend/services/core-service/src/main/java/com/concordia/cloudcowork/core/document/service/impl/DocumentServiceImpl.java) 的 `requireNoAgentEditing`：看父目录结构操作如何覆盖持锁文件。

## 11. 功能验收

2026-10-28 功能验收完成，没有压力测试：

- Core 构建与测试：292 项中 218 项执行通过、74 项依赖外部环境的已有测试跳过，0 失败；包含 26 项文件/租约测试及 2 项目录绕过防护测试。真实存储场景由下面的独立旅程补充，不把跳过测试计为通过。
- 前端：22 个测试文件、160 项测试通过；TypeScript 与生产构建通过。新增测试覆盖实际 LangChain 工具循环、焦点/失焦、迟到响应、取消、失锁、草稿保留和成功保存后的迟到续约错误。
- **Agent 文件旅程 9 组全部通过**，使用隔离 PG、Redis、真实 Core、RustFS、Edge 浏览器。包含身份权限/缺令牌/错文件令牌、两请求争同一 Agent 锁、申请重试幂等、父目录删除/移动拦截、过期令牌与旧版本保护。
- 专门持有 PG 文件行锁 6 秒，让一个最初通过验锁的保存请求等待到 4 秒测试租约过期；最终发布仍拒绝，版本和原文件字节不变。验证的是最终事务裁决，而不只是上传前的校验。
- 浏览器中仅打开标签页时，另一用户可以获取 Agent 锁；编辑区获得焦点后不可获取，持续聚焦跨越原租期后仍受续约保护，失焦后恢复。Agent 持锁时点击编辑区，只读并显示提示。
- **真实 DeepSeek 调用**完成 `open_file_for_edit → replace_file_text → save_file`，实际下载、修改、上传并用另一用户下载核对字节；已打开且没有草稿的编辑器自动更新。模型调用使用专门创建的测试文件，未发送业务用户文档。
- 两个确定性浏览器工具场景分别模拟“修改后取消”和“续约失败”：草稿保留、禁止上传、释放/过期回收正常。它们使用真实工具代码和存储 API，不另外调用真实模型，也不伪装成真实模型测试。
- **原有文件编辑旅程 8 组全部通过**：MD/TXT/CSV/XLSX/DOCX 的编辑、保存、下载、重开；Office 首次副本和再次保存；版本冲突保留草稿；VIEWER 只读；旧对象回收登记与空文件保存。

联调修复了两处问题：普通文本 CRLF 重载导致编辑区多出空行（现在内部规范为 LF、上传恢复原 CRLF）；成功保存释放锁后，晚到的旧续约失败可能反向报“失锁”（现在核对本次续约 token 和任务完成状态，另有受控异步回归测试）。

最终原始记录留在 Git 忽略的目录，后续按项目约定整理到独立测试分支：

| 记录 | 路径 |
| --- | --- |
| Agent 9 组旅程与截图 | `frontend/web/test-results/ccw_agentfile_a9a3a0784764/` |
| 原有编辑器 8 组旅程与截图 | `frontend/web/test-results/ccw_edit_5339400b226a/` |
| 保留的首轮 CRLF 显示失败记录 | `frontend/web/test-results/ccw_agentfile_f99879230625/` |

测试只创建和清理自己的临时数据库、Redis/RustFS 容器、存储卷、Core/Vite 进程，没有删除现有业务数据。报告针对当前工作区，不把基线 Git 提交冒充为这些新功能的冻结版本。

复跑前先构建 Core JAR，准备本机 PostgreSQL Docker、Redis/RustFS 镜像和 Playwright/Edge。真实 Agent 旅程读取被 Git 忽略的 `.secrets/agent-test.json`（模型地址、模型名和自己的 key），配置方法见阶段一说明；不将密钥写入源码、报告或构建产物。在 `frontend/web` 执行：

```powershell
# 指向本机已有 Playwright 模块；真实模型验收会使用测试账户额度。
$env:PLAYWRIGHT_MODULE = '本机已安装的/playwright/模块目录'
npm run test:agent-files
node scripts/file-editing-journey.mjs
```

Agent 旅程使用 18088/15175/16386/19003；人工编辑旅程使用 18086/15173/16384/19002。脚本会拒绝端口占用，独立启动并清理自己的资源；默认 WSL 发行版 `FedoraLinux-43`、root 用户。切勿把测试接口开放到公网。

部署更新时重启 Core，让 Flyway 自动应用 `V009__file_edit_leases.sql`，再更新前端。新 PUT 合约是必需令牌，旧前端不能与新 Core 混用。无需新部署 Agent 服务，现有 PG、Redis和 S3 配置继续使用；租期通过 `FILE_EDIT_LEASE_SECONDS`（默认 30）配置。

继续阅读：[Agent 阶段一数据流](agent-phase-1.md) → [普通文件存储与删除](../backend/services/core-service/FILES.md) → [人工文件编辑格式与限制](file-editing.md)。
