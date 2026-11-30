# 普通文件：最小上传、下载与删除

2026-10-28 补充：普通 FILE 已接入人工焦点许可和 Agent 独占租约。**对已有文件的 PUT 保存现在必须带 `leaseToken`**，旧客户端需一并升级；只打开标签页不占锁。锁、客户端下载修改上传、取消与草稿恢复的完整说明见 [Agent 文件编辑](../../../docs/agent-file-editing.md)。本轮新增 V009 迁移，以下早期记录保留其原日期和范围。

2026-10-27 补充：已支持普通文件元数据读取、带版本下载和整文件替换保存；前端支持 MD/TXT/CSV/XLSX/DOCX 基础编辑。下文“本版”保留 2026-10-23 初版背景，当前能力及边界以 [轻量文件编辑与保存](../../../docs/file-editing.md) 为准。

2026-10-23。业务放在现有 Core，未拆新微服务。对象存储采用 S3 API，本地为 WSL Docker 中的 RustFS 1.0.3；不需要购买云服务。文件字节不放 PostgreSQL，也不进入 Yjs/Redis 正文日志。

## 本版范围

- 单文件 **0～10 MiB**，multipart 上传；空文件合法，同目录同名返回 409，不覆盖。
- OWNER / ADMIN / EDITOR 可上传、重命名、移动和删除；VIEWER 可下载；退出空间、空间归档或账号不可用后拒绝新的下载请求。
- 前端文件树中有上传入口，普通文件显示下载按钮；不打开协作编辑器。
- 普通文件复用文件树的乐观版本、空间树锁、重命名/移动/目录删除逻辑。
- 固定下载为 `application/octet-stream` + `attachment` + `nosniff` + `no-store`，不把上传的 HTML 当网页执行。
- 本版文件流经过 Core，不做浏览器直传、公开 URL、分片、秒传、续传、内容预览、病毒扫描或存储总配额。仅适合受控开发/演示环境；公网部署需要额外配额、限流、TLS 和存储权限治理。

## 数据和代码位置

| 内容 | 存在哪里 |
| --- | --- |
| 名称、父目录、ltree 路径、创建者、版本 | 原 `core.document_node`，新增 `type=FILE` |
| 节点 ID、对象 key、字节数、创建时间 | `core.file_object`，节点删除时外键级联删除此元数据 |
| 待回收对象 key、下次执行时间、是否已领取、次数、最近错误 | `core.file_cleanup` |
| 文件编辑 token、用户、客户端实例、HUMAN/AGENT 模式与到期时间 | `core.file_edit_lease`，V009 新增；节点删除时级联清理 |
| PDF/图片/ZIP 等实际字节 | 私有 S3 桶中的对象 |

迁移为 `V008__ordinary_files.sql`，Core 正常启动时由 Flyway 执行；不修改历史迁移。本轮真实联调使用临时库，没有改写开发业务库。部署新代码时必须一并执行 V008；回退到不认识 FILE 的旧服务不安全。

普通实体 `file/model/entity/FileObject` 贯穿 Mapper/Service，没有额外 snapshot/converter 层；联查 `name` 仅用于当前下载名称。`FileService` + `FileServiceImpl` 处理业务，`FileController` 负责 HTTP；下载使用 Spring Resource 流式响应，不把完整文件转成 `byte[]`。

`ObjectKeys.file(workspaceId)` 统一生成 `files/{workspaceId}/{UUID}`。前端只传文件和父节点 ID，不传桶、对象 key、磁盘路径或下载 URL。文件名不进入存储路径；重命名/移动只修改数据库目录，不复制对象。

## 上传为什么有一张待清理表

1. 先查当前空间权限、文件名/大小、父目录。
2. 插入一条 **1 小时后可回收** 的记录，然后流式 PUT 到对象存储；这时不持有树锁或数据库事务。
3. PUT 成功，获取原有空间树锁；在一个短数据库事务内重新验权，取消仍有效且未被回收领取的记录，创建 FILE 节点并保存文件元数据。
4. 事务提交后解锁，HTTP 201 返回 `ApiResponse<DocumentNode>`，没有再套新业务 DTO。

如果存储成功但同名冲突、父目录被删除、用户被撤权、数据库失败或进程崩溃，未发布的对象仍有回收记录，1 小时后可被清理。这个保守窗口不是上传最长执行时间；SDK API 调用有 30 秒上限。

不能在 catch 中直接删除对象：数据库提交回执丢失时，事务可能已经成功；贸然删除会让可见节点指向不存在的文件。因此以同事务取消/保留的回收记录为依据。已超时或已被回收领取的上传不能再发布。

## 下载和删除

下载先用一条 SQL 查询当前用户、成员及空间状态，再查同空间 FILE 元数据，打开 S3 流并传回。没有可绕过撤权继续使用的长期直链，也没有把这种低频下载验权放入 Yjs 的逐次编辑热路径。已经开始传输的响应不能在撤权后撤回；不承诺跨服务全局原子撤权。

删除沿用原节点接口：**同一数据库事务内，先把子树中普通文件的 key 写入回收表，再删除目录节点/文件元数据**。事务失败两者一起回滚；Yjs DOCUMENT 的既有 Outbox 清理不受影响，FILE 不产生文档协作事件。

HTTP 删除成功代表目录和元数据已删除，后续下载立即 404；对象字节稍后删除。单独调度线程默认每 30 秒领取最多 4 个，`SKIP LOCKED` 原子领取，网络调用不占 SQL 事务。失败或进程中断后 2 分钟可再次领取；对象 key 不复用，重复删除安全。存储暂时停机不阻止目录删除，也不会遗失清理记录。持续失败时保留任务并记日志，不假装清理成功。

```sql
SELECT object_key, available_at, claimed, attempts, last_error
FROM core.file_cleanup ORDER BY available_at LIMIT 100;
```

## 接口

所有接口使用原有 Bearer JWT，上传/下载都必须带 `Authorization`。

| 方法 / 路径 | 请求及返回 |
| --- | --- |
| `POST /api/v1/workspaces/{workspaceId}/files` | multipart `file` 必填，`parentId` 可选；201，`ApiResponse<DocumentNode>`，type=FILE |
| `GET /api/v1/workspaces/{workspaceId}/files/{nodeId}` | 当前元数据及 `rowVersion`；200，`ApiResponse<DocumentNode>` |
| `POST /api/v1/workspaces/{workspaceId}/files/{nodeId}/edit-lease` | JSON `{clientId:UUID,mode:"HUMAN"或"AGENT"}`；200，`ApiResponse<FileEditLease>`（token、expiresAt、mode 等）；冲突 409 |
| `PUT /api/v1/workspaces/{workspaceId}/files/{nodeId}/edit-lease` | JSON `{token:UUID}`；200，续约后的租约；过期或持有者错误 409 |
| `DELETE /api/v1/workspaces/{workspaceId}/files/{nodeId}/edit-lease?token=...` | 当前用户匹配 token 幂等释放；200，`ApiResponse<Boolean>` |
| `PUT /api/v1/workspaces/{workspaceId}/files/{nodeId}/content?rowVersion=...&leaseToken=...` | multipart `file`，完整替换字节；200，新版本 `ApiResponse<DocumentNode>`；旧版本或租约失效 409；缺少必需参数 400 |
| `GET /api/v1/workspaces/{workspaceId}/files/{nodeId}/content` | 200 文件流；**不是 JSON/ApiResponse**；失败仍返回原统一 JSON 错误 |
| `DELETE /api/v1/workspaces/{workspaceId}/nodes/{nodeId}?rowVersion=...` | 200，`ApiResponse<Boolean>`；可删单文件或整棵目录 |
| 原节点 PATCH 名称/父目录、GET 子目录 | 原接口继续适用 FILE |

内容 GET 可选 `rowVersion`，编辑器必须带上元数据版本，防止版本和字节不匹配。替换保存复用原对象存储与 `file_cleanup`，新对象上传后再用短事务 CAS 版本、替换 key、登记旧对象延迟回收。2026-10-28 起同时校验 `leaseToken`：上传前检查一次，最终 PG 节点行锁事务内再核对用户、token、数据库时钟有效期和版本；租约表由 V009 创建。

人工焦点与 Agent 申请都经过同一个 PG 文件节点行锁，HUMAN 彼此可共存、AGENT 与任何活跃许可互斥。许可默认 30 秒，`FILE_EDIT_LEASE_SECONDS` 可设为 3～120 秒。续约失败、过期或释放后的旧 token 不允许保存；对应错误为 `FILE_EDIT_BUSY` / `FILE_EDIT_LEASE_LOST`，均 409。锁 token 只给申请客户端，不交给模型。文件本身或包含该文件的父目录在 Agent 独占期间不能重命名、移动、删除。

匿名 401；非成员或跨空间对象 404；VIEWER 写入 403；同名/旧版本/非法父目录 409；无效名称/上传字段 400；超过 10 MiB 为 413；存储不可用为 503。公共 JSON 节点创建不接受 FILE，必须通过上传入口，不能先造一个空壳文件；普通 FILE 也不能领取 WebSocket ticket。

## 本地启动

在 WSL root 终端（开发期间保留终端，防止本机 WSL 空闲自动退出）：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
systemctl start docker
docker compose --profile files up -d postgres redis file-storage
```

在 Core 的 IDEA 环境变量中添加以下值，然后按原 `local` profile 启动：

```text
FILE_STORAGE_ENABLED=true
FILE_STORAGE_ENDPOINT=http://127.0.0.1:19000
FILE_STORAGE_BUCKET=concordia-files
FILE_STORAGE_ACCESS_KEY=concordia-local
FILE_STORAGE_SECRET_KEY=local-file-storage-123456
FILE_STORAGE_CREATE_BUCKET=true
```

这些默认凭据仅用于回环地址开发；Docker 和 Core 两端必须一致。`CREATE_BUCKET=true` 允许首次上传时创建私有桶，生产应预建桶并关闭此选项，用最小权限账户。默认配置不启用存储，因此未配置这些变量时其他 Core 功能仍能启动，文件接口返回 503。

RustFS 仅绑定本机 19000，控制台关闭；Compose 的 `file_storage_data` named volume 保留字节，`mem_limit=512m` 是开发资源保护，不是容量认证。Core 的元数据和 RustFS 数据卷需配套备份；只有一份逻辑库备份不包含文件字节。不要执行 `docker compose down -v`，这会删除持久卷。

前端按原方式 `npm run dev`，现有 `/api` 代理即可；新增上传表单由浏览器设置 multipart boundary，不手写 JSON Content-Type。下载复用登录刷新逻辑，浏览器在上限 10 MiB 范围内生成 Blob 保存到本地。

## 功能验证（2026-10-23）

- Core 定向 **58 项**：FileService、文档创建/移动/删除、ticket 单元测试全部通过。
- 隔离真实 PG 中 **31 项** DocumentNodeSchemaTest 全部通过，包含 V008 迁移、重复迁移、目录事务/约束回归。
- 前端 **52 项**测试、TypeScript 检查与生产构建通过。
- 实际 Core + PG + Redis + RustFS **11/11** 功能场景通过，59 次应用 HTTP 请求；包括空文件/10 MiB/超限、逐字节 SHA-256 比对、私有桶、越权/撤权、重名回滚与孤儿回收、重命名/移动、Core 重启、目录级清理、数据库删除失败回滚，以及真实存储停机/重启后清理重试。
- 失败尝试保留：首轮脚本把普通文件 ticket 的 400 误写成 409；次轮邀请夹具漏传必填 `expiresInHours`。修正测试契约后完整通过，没有把未执行场景算通过。
- 本轮没有浏览器操作、压力测试、多节点存储验证或生产高可用认证。未来对象存储配置、IAM、桶策略由部署方管理，不将本地账户当生产安全配置。

复跑：先构建 Core JAR，再在仓库根执行 `node backend/services/core-service/scripts/file-e2e.mjs`。Windows/WSL 默认路径见脚本，可用 `FILE_TEST_JAVA`、`FILE_TEST_WSL_DISTRO`、`FILE_TEST_PG_CONTAINER` 覆盖。它拒绝已占用的 8080/16382/19001，只创建并清理自己的随机数据库、Redis/RustFS 容器和存储卷；现有业务数据不参与测试。需事先启动 PG Docker，准备脚本指定镜像。

摘要和日志在 `target/file-e2e-<runId>/`（Git 忽略），最终通过 runId 为 `214fd2f4d8b0`。测试的是本次未提交工作区，不把原 HEAD `a2b8ad5` 冒充为新增功能的冻结实测提交。整理提交时，原始结果继续按约定放独立测试分支。

实现参考：[AWS Java SDK 已知长度流式上传](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/best-practices-s3-uploads.html)、[RustFS 官方 Docker 启动说明](https://docs.rustfs.com/en/installation/container/docker)、[RustFS 1.0.3](https://github.com/rustfs/rustfs/releases/tag/1.0.3)。本地使用 Java SDK 2.57.3；没有引用第三方教程拼接签名来实现业务存储客户端。
