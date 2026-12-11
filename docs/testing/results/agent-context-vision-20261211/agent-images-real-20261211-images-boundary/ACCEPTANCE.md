# Agent 图片与记忆边界复验 · 20261211-images-boundary

日期：2026-12-11（Asia/Shanghai）。20次真实页面任务，49次真实模型请求；所有HTTP状态200，其中主动取消1次，完整响应取证48份。

本地最新前端 + Edge + 实际云端Core/文件API + DeepSeek原生图片。没有mock、OCR或并发压测。本轮未提交/推送或更新云端前端。

## 检查结果

| 检查 | 最终结果 |
|---|---|
| boundary native PNG JPEG WebP GIF formats and MIME sniffing | 通过 |
| boundary image catalog paginates five plus one without pixels | 通过 |
| boundary invalid images give actionable errors and next read still works | 通过 |
| boundary catalog explicit counts are accurately reported by model | 通过 |
| boundary version conflict is explicit and causes no stale image download | 通过 |
| boundary transitive image reference survives compression deletion revoke and re-enable | 通过 |
| boundary cancelled task keeps journaled original and restores after refresh | 通过 |
| cleanup own test files and images only | 通过 |

## 发现和修正

1. **可重现问题：损坏图片和伪装扩展名返回笼统READ_FAILED。** 初次断言失败、模型原答和请求16–20均保留；助手当时明确表示无法解释失败原因。修复后区分INVALID_IMAGE_DATA与UNSUPPORTED_IMAGE_FORMAT，同任务下一张正常图仍可读取。
2. **模型口头计数错误：** task 7的第1页工具实际返回5项，模型说4项且列出5个名称。增加returnedCount后，单独复测真实模型准确报告5、1、6。初次计数错误未改写，不把这次修正视为模型永远不会口误。
3. **转引闭环：** A→B→C选择真实问答；历史摘要、删除A/B、刷新后C恢复哈希一致原图。撤销B来源阻止像素读取；重新勾选已删除来源成功恢复。服务器文件仍在，但本项恢复请求没有下载文件；服务器文件删除后的恢复已由前轮验收覆盖。
4. **取消闭环：** 真实看图后的输出流被用户停止，turn标记cancelled；刷新后原图哈希与颜色识别一致。

## 证据与清理

- [机器核验](verification.json)、[累计报告](report.json)，保留失败与最终通过条目。
- requests/保存原始请求与可完成的流式答复，task-*-history.json.gz保存对应实际IndexedDB记录；不保存模型隐藏推理。
- 原图SHA-256以及每次请求的nativeParts见verification.json。图片由真实image_url传输，未OCR、未重编码、未替换模型响应。
- 空间21已归档，专用测试文件删除，本地图片剩余0张。测试账号保留（无自助删号接口），凭据和浏览器profile仍只在被git忽略的.secrets。
- 测试进程结束并释放本轮Vite、MCP桥及浏览器。
- npm run build通过；已有大chunk体积提示仍存在。

## 截图

![09-native-formats.png](09-native-formats.png)

![10-invalid-image-recovery.png](10-invalid-image-recovery.png)

![11-transitive-reenabled.png](11-transitive-reenabled.png)

![12-cancelled-original-restored.png](12-cancelled-original-restored.png)

## 边界

当前结论只覆盖实际配置的DeepSeek模型和桌面Edge；动态GIF多帧、所有供应商、移动端、浏览器实际磁盘耗尽均未宣称通过。原图历史仍是本机快照，不跨设备同步。
