# 图片去重与来源索引：针对性真实复验

日期：2026-12-11，Asia/Shanghai。接续[原图恢复完整验收](../agent-images-real-20261211-images-a/ACCEPTANCE.md)。

代码检查发现：当同一张图片既在当前会话、又在已选引用中，按图片ID去重索引会保留当前会话项而省去引用项。工具显式指定referenceId时因此可能误报不存在。

修复仅改变索引键：当前会话索引和每个referenceId各自保留来源；原Blob仍在同账号内按SHA-256去重。没有放宽账号或来源授权，也没有生成重复二进制文件。

## 实际验证

使用真实Edge、当前应用、云端业务后端、DeepSeek API。以 `AGENT_REAL_CASES=deduplicated|cleanup` 只运行针对性场景及清理；不使用mock。

1. 上传真实PNG，由第一个会话通过 `read_image` 读取原图。
2. 第二个会话独立读取同一个文件。两条历史图片的sourceSessionId不同、imageId相同；IndexedDB只有一条Blob记录。
3. 在第一个会话勾选第二个来源，真实模型浏览并选入引用；此轮没有发送图片像素。
4. 明确要求用 `imageId + referenceId` 读取该引用。模型按实参调用一次 `read_history_image`，返回的referenceId准确；请求中的图片解码哈希等于原PNG，没有改用本会话来源代替。
5. 删除两个会话和本轮文件，图片Blob归零，归档测试空间；没有修改之前的数据。

两类检查均通过，共4次页面任务、12次真实模型请求。最终TypeScript/Vite构建通过，`git diff --check`通过；没有压测或部署。

证据：[完整报告](report.json)、[实际页面](08-deduplicated-provenance.png)、`requests/`中的真实请求与SSE、`task-*-history.json.gz`、[核验记录](verification.json)、[校验清单](MANIFEST.sha256)。凭据及浏览器profile保留在被忽略的`.secrets`，不属于交付证据。
