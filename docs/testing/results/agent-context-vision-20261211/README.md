# Agent 上下文、联网与原图验收归档

日期：2026-12-11。测试分支 `backend/testing-agent-context-vision-20261211`；归档基线 `c6a5cb9`，功能提交 `7dc1ac2`，以前的Git提交与测试分支均保留。

这些是几轮迭代中的原始记录，不是同一个最终SHA的重复验收。早期发现的缺口由后续记录验证修正；错误、失败请求和截图未覆盖删除。后续云端部署和真实用户流程另追加记录。

| 阶段 | 材料 | 范围 |
|---|---|---|
| 早期确定性回归 | [报告](agent-context-browser/README.md) | 使用模型/业务fixture；明确不是付费真实模型验收，保留历史事实 |
| 上下文与联网真实验收 | [报告](agent-context-real-20261211-a/ACCEPTANCE.md) | 32次页面任务、156次模型请求尝试；实际云端业务与Exa MCP |
| 深入探索 | [报告](agent-exploration-real-20261211-b/ACCEPTANCE.md) | 40次任务、208次请求尝试；包含图片入口和持久化尚未实现的诊断，不混作最终完成 |
| 图片实现后验收 | [报告](agent-images-real-20261211-images-a/ACCEPTANCE.md) | 15次任务、47次请求；原生图片、压缩、删除来源及文件后恢复 |
| 同图多来源复验 | [报告](agent-images-real-20261211-images-dedup/ACCEPTANCE.md) | 4次任务、12次请求；原Blob去重与来源索引分开 |
| 图片和转引边界 | [报告](agent-images-real-20261211-images-boundary/ACCEPTANCE.md) | 20次任务、49次请求；格式、损坏、转引、撤销、取消 |
| 尺寸和配额复验 | [报告](agent-images-real-20261211-images-limits/ACCEPTANCE.md) | 7次任务、14次请求；解码前限制、真实IndexedDB配额 |

## 证据保护

原始材料共1089份，15,609,353字节；每份复制后核对SHA-256。`SHA256SUMS`列出归档文件的完整校验值，目录级`.gitattributes`禁止Git改写换行。
已检查所有原始文本和gzip解压内容，不包含已知模型密钥、测试密码、桥接token或私钥。私有配置与浏览器profile未归档；测试数据均为专用账号与合成资料。
后续用户流程仍只用小规模功能测试，不进行并发压测。

## 云端上线与自然用户流程

[云端真实用户验收](agent-cloud-real-20261211-release-a/ACCEPTANCE.md)：直接访问已部署HTTPS页面，9组场景、9次自然语言任务、33次真实模型请求，含真实邀请/人工焦点冲突/只读权限/跨会话恢复/Exa搜索。三个测试脚本问题及修复过程保留。

[部署回执](deployment/receipt.json)记录新旧源码SHA、公开页面哈希和回退目录。前端静态发布，不重启未变化的后端容器；[最终健康状态](deployment/final-health.log)通过。
