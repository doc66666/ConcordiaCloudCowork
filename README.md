# ConcordiaCloudCowork

ConcordiaCloudCowork 是一个面向实时协作场景的云端协作平台，项目重点是以 Java 微服务、分布式系统和高并发处理能力构建完整后端。

## 当前进度

第一阶段已经完成 `core-service` 的认证基础能力：

- 用户注册、登录和 BCrypt 密码校验
- Redis 登录限流
- RS256 JWT Access Token
- Refresh Token 轮换与重放检测
- PostgreSQL Refresh Session 管理
- Redis Access Token 黑名单与即时注销
- 统一 `ApiResponse` 和异常响应

## 项目结构

```text
backend/services/core-service/   当前 Java 21 Spring Boot 服务
deploy/compose/local/            PostgreSQL、Redis、Nacos 本地环境
docs/                            架构、实施计划和 API 文档
```

## 本地基础设施

在 WSL 中进入 `deploy/compose/local`，复制环境变量示例并启动容器：

```bash
cp .env.example .env
docker compose up -d
```

Java 应用使用 `local` Profile，从 Windows/IDEA 启动 `core-service`。

详细步骤参见 [Day 1 启动文档](docs/10-day-1-bootstrap.md)，当前已实现认证接口参见 [OpenAPI 文档](docs/api/openapi-implemented-auth-v0.1.yaml)。
