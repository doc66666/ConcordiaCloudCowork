# Agent 图片与记忆边界复验 · 20261211-images-limits

日期：2026-12-11（Asia/Shanghai）。7次真实页面任务，14次真实模型请求；所有HTTP状态200，其中主动取消0次，完整响应取证14份。

本地最新前端 + Edge + 实际云端Core/文件API + DeepSeek原生图片。没有mock、OCR或并发压测。本轮未提交/推送或更新云端前端。

## 检查结果

| 检查 | 最终结果 |
|---|---|
| boundary native PNG JPEG WebP GIF formats and MIME sniffing | 通过 |
| boundary safety rejects oversized headers before decoding and preserves storage quota | 通过 |
| cleanup own test files and images only | 通过 |

## 发现和修正

**尺寸检查前移：** 原先先createImageBitmap解码，再检查2000万像素。现在先读取格式头中的尺寸并拒绝超限，再由浏览器完整解码并复核，仍保留原始字节。有效PNG/JPEG/WebP/静态GIF在这次修改之后逐一重新发送给真实模型并核对哈希。超尺寸PNG真实上传后，read_image返回IMAGE_DIMENSIONS_TOO_LARGE，没有发送像素。

## 补充原生浏览器检查（不冒充模型任务）

独立IndexedDB库使用生产AgentHistoryStore写入256张不同的1像素PNG，共22528字节；第257张拒绝，重复图复用已有Blob，原256张完整保留。删除会话后可再次保存，独立测试库已删除。

空文件、5MiB+1输入和PNG/GIF/JPEG/WebP的超尺寸头部均按预期拒绝。超尺寸头部是恶意/损坏输入测试，不会实际申请2500万像素画布。没有填满64MiB或施加并发负载。

## 证据与清理

- [机器核验](verification.json)、[累计报告](report.json)，保留失败与最终通过条目。
- requests/保存原始请求与可完成的流式答复，task-*-history.json.gz保存对应实际IndexedDB记录；不保存模型隐藏推理。
- 原图SHA-256以及每次请求的nativeParts见verification.json。图片由真实image_url传输，未OCR、未重编码、未替换模型响应。
- 空间22已归档，专用测试文件删除，本地图片剩余0张。测试账号保留（无自助删号接口），凭据和浏览器profile仍只在被git忽略的.secrets。
- 测试进程结束并释放本轮Vite、MCP桥及浏览器。
- npm run build通过；已有大chunk体积提示仍存在。

## 截图

![09-native-formats.png](09-native-formats.png)

![13-image-limits.png](13-image-limits.png)

## 边界

当前结论只覆盖实际配置的DeepSeek模型和桌面Edge；动态GIF多帧、所有供应商、移动端、浏览器实际磁盘耗尽均未宣称通过。原图历史仍是本机快照，不跨设备同步。
