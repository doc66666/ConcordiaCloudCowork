# 分支与发行约定

v1.0.0 将现有开发历史通过普通 merge commit 汇入 main；不 squash、不 rebase、不 force push。原始提交、实验与失败记录保留。

## 以后用哪个分支

| 分支 / 标签 | 职责 |
| --- | --- |
| `main` | 默认克隆与下一轮功能开发基线，包含完整首版功能和部署说明。 |
| `v1.0.0` | 首个稳定源码发行的固定标签，不移动；GitHub Release 提供说明与源码包。 |
| `agent` | 保留 Agent 开发线，已合入首版；继续该方向时先与 main 同步。 |
| `backend/development`、`backend/workspace-foundation` | 历史阶段分支，保留原提交，不再作为最新入口。 |
| `backend/testing*` | 独立测试证据，保留原分支，不整体合并进 main。 |
| `backend/testing-release-v1-20261201` | 首版当前验收与此前未归档的 MCP/真实模型/单机部署记录。 |
| `archive/branches/pre-v1-*` | 固定发布前的 main、两条旧业务分支和软亲和实验尖端，便于追溯。 |

本次采用入口和角色整理，**没有删除旧分支**。新增功能从 main 开短期分支、普通合并；测试记录单独建分支，并在测试索引链接完整 SHA。性能测试仍需独立明确范围，发行不自动触发压测。

本机 `backend/testing` 曾比同名远端多17个提交，因此不执行 `git push --all` 或重置；旧报告以远端固定 SHA 为准。软亲和本地实验分支通过归档标签保存，已采用的路线仍在 main 历史内。

## 整理前的远端定位点

以下是首版整理前的引用，不表示 main/agent 后来仍停留在这些提交。其他历史测试分支本次不移动。

| 原远端分支 | 整理前完整提交 |
| --- | --- |
| `agent` | `8eadfc01f3b1aa77787b1844e64378940791f756` |
| `backend/development` | `0f30344c8c84fc5aef2ecf29a27dd8eda0e942d6` |
| `backend/testing` | `13dfefd8341e4b8672c83d8515d8344532335b77` |
| `backend/testing-agent-20261028` | `28b29a2675a7da3ecc7f69ae10b677eb6974fd2d` |
| `backend/testing-agent-memory-20261117` | `fb7dc2420df9442ee4f5a66eda8f586ae387250c` |
| `backend/testing-agent-memory-real-20261117` | `ff0e8d1091548b1537424d258cdc77f7547f7739` |
| `backend/testing-agent-ui-20261117` | `9e40714d7e42319c170b4a1fb6cc9074c03d5593` |
| `backend/testing-chat-e2e-20261022` | `ed3352020d1fd8f31e43e596dda1c3b10d093203` |
| `backend/testing-cloud-concurrency` | `8df63afc6f12659b089cb49085fd8c665e707a4b` |
| `backend/testing-cloud-revalidation-20261021` | `e45887541df39a4efac83423f852a57677cec5ad` |
| `backend/testing-driver-ab-20261021-082105` | `94c482c73bc748b37790294736baff56a36440aa` |
| `backend/testing-file-editing-20261027` | `67348c46ad0242c2c68abfa752bea296f7dcc172` |
| `backend/testing-files-members-20261023` | `27bcc6b7262bb8c99aea83b3e4081cff7bc44a16` |
| `backend/testing-recovery-notifications-20261023` | `184c151f5c1e70d21016416766a7187d64b7a409` |
| `backend/testing-user-audit-repair-20261130` | `c572ee5f7cd95da49497a5b0e2217992a32ec777` |
| `backend/testing-web-experience-20261025` | `21bade36d5593702057bdc2bb7ef4f21c397cdd7` |
| `backend/testing-web-visual-20261025` | `fb7f322835a4039f066fc6d6b626e3f76bae3086` |
| `backend/workspace-foundation` | `1985af5072d36f1ff59d1cc6fe0aa5ed95d8c74a` |
| `main` | `72f9f281d603e1ba2b9b2c1bfe5bff217d146ca4` |

查阅[测试索引](../testing/README.md)，了解每条记录的真实场景与限制。不要用报告提交日期代替测试执行日期。
