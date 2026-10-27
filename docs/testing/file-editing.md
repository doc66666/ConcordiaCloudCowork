# 轻量文件编辑功能验收（2026-10-27）

本轮没有压测，不产生并发容量结论。

## 已通过

- Core `FileServiceTest`：11 项，涵盖上传、下载、替换、旧版本拒绝、上传后撤权、事务失败不提前删对象等分支。
- 前端：18 个测试文件、92 项测试通过，TypeScript 检查和生产构建通过。
- 真实功能脚本：8 组场景全部通过。使用真实 PostgreSQL、Redis、S3、Core HTTP、Vite 和 headless Edge，不 mock 保存响应。

8 组场景：

1. 只读成员保存 403；空文件保存、版本递增；过期版本读写 409；旧对象登记延迟回收。
2. TXT 在真实 CodeMirror 中修改、保存、下载核对并重开。
3. MD 修改、标题预览、保存、下载核对并重开。
4. CSV 修改、保存和重开，保留前导零。
5. XLSX 修改、另存、二次保存、重开；保留第二张工作表；原件字节不变。
6. DOCX 修改、标题格式、导出解析、二次保存和重开；原件字节不变。
7. 使用真实 FileBrowser 组件打开文件：首次另存后切换到新副本标签，下一次保存更新同一节点，没有重复创建副本。
8. 页面加载后另一个请求更新文件，当前页面保存收到冲突，草稿仍在；切换 VIEWER 后不能编辑且没有保存按钮。

单元测试另外覆盖 CSV 引号、字段内逗号与换行、空末记录、非法 UTF-8、超限拒绝，以及 XLSX 数字/公式/基本样式往返。

验证中修正了 Tiptap 切换 editable 时误触发更新、导致载入/保存后误报 dirty 的问题；CodeMirror 的只读状态同时配置 `EditorState.readOnly` 与 `EditorView.editable`。早期脚本的浏览器裸模块导入、对 DOCX 标题额外粗体的过严断言、文件名选择器也已修正，失败运行与成功运行分别留档，不把失败算通过。

## 如何复跑

先启动现有 WSL Docker PostgreSQL（默认 `FedoraLinux-43`、容器 `concordia-cloud-cowork-local-postgres-1`、端口 15432），准备项目现有 JWT 密钥。开发凭据沿用项目配置。Docker 需要已有 Redis 8.10.1-alpine 和 RustFS 1.0.3 镜像。

```powershell
# 仓库根目录；JAVA_HOME 指向 JDK 21，Maven/Node 在 PATH。
mvn -pl backend/services/core-service -Dtest=FileServiceTest test
mvn -pl backend/services/core-service -DskipTests package
cd frontend/web
npm ci
npm test
npm run build
# 指向你已安装的 playwright 模块目录；测试默认使用本机 Edge。
$env:PLAYWRIGHT_MODULE='C:/path/to/node_modules/playwright'
node scripts/file-editing-journey.mjs
```

脚本占用 18086（Core）、15173（Vite）、16384（临时 Redis）、19002（临时 S3）；启动前检查占用，不结束已有用户进程。可用 `JOURNEY_JAVA`、`JOURNEY_WSL_DISTRO`、`JOURNEY_PG_CONTAINER` 指定本机环境。其余默认值与仓库 Windows/WSL 开发环境一致。

脚本创建 `ccw_edit_<随机ID>` 临时数据库、独立 Redis/S3 容器与数据卷，`finally` 清理，正常开发库不作为测试目标。输出放在 `frontend/web/test-results/ccw_edit_<ID>/`：JSON 报告、服务日志、每种格式截图和工作台截图。该目录被 gitignore 忽略；原始证据单独归档到 `backend/testing-file-editing-20261027`，固定入口见[测试索引](README.md)。代码和可复跑脚本保留在开发分支。

当前最终成功运行记录为 `ccw_edit_75e2dafa2503`；此前 `ccw_edit_d64822236209` 也通过。最终报告明确 `passed=true`，没有清理错误。失败运行仍保留各自报告，可追溯修正过程。

## 验证边界

浏览器测试加载生产 FileEditor / FileBrowser 组件与真实 API，但使用简化宿主页；不重复测试登录页面和整个聊天/Yjs 导航流程。DOCX 只验证基础正文和标题，不代表复杂 Office 排版兼容性认证。公式计算、实时附件协同、浏览器崩溃恢复、移动端完整体验、病毒扫描及公网部署均不在本轮范围。

生产构建仍有 >500 kB 分块提醒，主要包括原有入口及 ExcelJS；文件编辑器约 149 kB，富文本编辑器独立按需分块约 447 kB（未 gzip），MD/TXT 不需要先加载 DOCX 编辑引擎。

使用方式及保存事务：[轻量文件编辑与保存](../file-editing.md)。
