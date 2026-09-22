# 从空目录到第一次启动：逐步操作手册

> 状态：Draft v0.2  
> 使用原则：一次只完成一关；验收不通过就停在本关，不继续叠加依赖  
> 本机分工：Java 在 Windows IDEA 中运行；PostgreSQL、Nacos 等基础设施在 WSL Docker 中运行

## 0. 先固定技术栈，不再漂移

| 能力 | 固定选择 | 什么时候加入 |
|---|---|---|
| 业务后端 | Java 21 + Spring Boot | 现在 |
| 数据库 | PostgreSQL | 第 3 关 |
| ORM/迁移 | MyBatis + Flyway | 第 4 关 |
| 注册/配置中心 | Nacos | 第 5 关，只做注册验证 |
| 实时 WebSocket | Java + Netty | 实时协作阶段 |
| 异步事件 | RocketMQ + Transactional Outbox | 有可靠领域事件以后 |

这里没有 Kafka。Netty 也不是需要单独启动的中间件：它是以后写进 Java `collaboration-service` / `realtime-gateway` 的网络库。RocketMQ 才是以后通过 WSL Docker 启动的消息中间件。

今天不要安装或配置 Redis、RocketMQ、Netty、搜索引擎、对象存储、前端和 Yjs。

## 1. 今天真正的完成线

今天按顺序完成五关：

```text
第 1 关：WSL Docker 可用
    ↓
第 2 关：Windows IDEA 启动空 core-service
    ↓
第 3 关：WSL Docker 启动 PostgreSQL
    ↓
第 4 关：core-service 成功连接 PostgreSQL
    ↓
第 5 关：Nacos 启动，core-service 注册成功
```

某一关卡住时，只记录这一关的错误。不要为了“试试”提前复制后面的依赖或配置。

Git 仓库今天不建；Java 应用今天不制作 Docker 镜像。

---

# 第 1 关：只验证 WSL Docker

## 1.1 打开 WSL 终端

执行：

```bash
docker version
docker compose version
docker run --rm hello-world
```

## 1.2 通过标准

- `docker version` 同时显示 Client 和 Server；
- `docker compose version` 显示 Compose v2；
- 最后一个命令打印 `Hello from Docker!`。

如果失败，到这里停止。此时问题属于 Docker 环境，与 Java、PostgreSQL、Nacos 都无关。

通过后进入项目目录：

```bash
cd /mnt/d/ConcordiaCloudCowork
pwd
```

这台机器会在最后一个 WSL 前台会话退出后自动关闭发行版。开发期间保留一个 WSL 终端窗口，不要在基础设施仍需使用时关闭所有 WSL 会话。

预期路径是：

```text
/mnt/d/ConcordiaCloudCowork
```

---

# 第 2 关：先启动一个完全不连接中间件的 Java 应用

这一关故意不加 PostgreSQL、MyBatis、Flyway、Spring Cloud 或 Nacos。先证明 IDEA、JDK、Maven 和 Spring Boot 本身是通的。

## 2.1 先理解父 POM 与微服务的关系

根目录的 `pom.xml` 同时承担两个构建职责：

1. **aggregator**：让根目录可以一次构建选中的服务模块；
2. **parent**：统一 Java 版本、依赖 BOM 和 Maven plugin 规则。

它不是一个 Java 服务，没有 `src/main/java`，不会启动、监听端口或参与服务调用。`core-service` 虽然在 Maven 上继承它，但在运行上仍是独立 Spring Boot 应用，有自己的启动类、配置、JAR、端口和进程。

```text
ConcordiaCloudCowork/
├─ pom.xml                              # 只负责构建，不是服务
└─ backend/
   ├─ services/
   │  ├─ core-service/pom.xml           # 当前，独立 Spring Boot 应用
   │  ├─ collaboration-service/pom.xml  # 以后，独立 Spring Boot 应用
   │  └─ search-service/pom.xml         # 以后，独立 Spring Boot 应用
   └─ gateways/
      ├─ api-gateway/pom.xml            # 以后，独立 Spring Boot 应用
      └─ realtime-gateway/pom.xml       # 以后，独立 Spring Boot/Netty 应用
```

Maven 的“父子 POM”不代表服务之间存在父子关系。真正需要禁止的是：一个微服务直接依赖另一个微服务的实现 JAR、Mapper、Entity 或数据库表。

这个项目采用 monorepo，所以共享一个构建 parent。若将来拆成多个 Git 仓库，可以把公共 parent 发布成单独版本，或者让每个服务拥有自己的构建 POM；这不会改变服务接口和部署边界。

## 2.2 固定 Maven 坐标与 Java 包名

| 项目 | GroupId | ArtifactId | Java package |
|---|---|---|---|
| 根构建工程 | `com.concordia.cloudcowork` | `concordia-cloud-cowork-parent` | 无 Java 代码 |
| `core-service` | 继承 `com.concordia.cloudcowork` | `core-service` | `com.concordia.cloudcowork.core` |

`org.example` 是 IDEA/Spring Initializr 的演示占位命名，不是 Java 项目必须使用的前缀。本项目用 `com.concordia.cloudcowork` 取代它：

```text
org.example.demo                       # 教程占位，不使用
com.concordia.cloudcowork.core         # 本项目实际根包
com.concordia.cloudcowork.core.identity
com.concordia.cloudcowork.core.workspace
com.concordia.cloudcowork.core.document
```

以后提取成独立服务时，启动包分别使用 `com.concordia.cloudcowork.identity`、`com.concordia.cloudcowork.collaboration` 等，不使用 `org.example`。

## 2.3 在 IDEA 创建工程与模块

不要把根目录创建成一个 Spring Boot 应用。按下面的方式操作：

1. IDEA 选择 `File → New → Project → Empty Project`。
2. Name 填 `ConcordiaCloudCowork`，Location 选择 `D:\ConcordiaCloudCowork`。
3. 在根目录创建普通文件 `pom.xml`，内容使用下一节。
4. 选择 `File → New → Module → Spring Boot`（部分版本显示为 Spring Initializr）。
5. 模块 Location 指向 `D:\ConcordiaCloudCowork\backend\services\core-service`。
6. Language 选 Java，Build system 选 Maven，JDK 选 21。
7. Group 填 `com.concordia.cloudcowork`。
8. Artifact/Name 填 `core-service`。
9. Package name 填 `com.concordia.cloudcowork.core`。
10. 先只选择 Spring Web、Validation、Actuator；生成后用第 2.5 节的 POM 覆盖生成内容。

如果 IDEA 版本没有 `Empty Project`，直接 `File → Open` 打开 `D:\ConcordiaCloudCowork`，再从第 3 步开始。

最终目录应为：

```text
ConcordiaCloudCowork/
├─ pom.xml
└─ backend/
   └─ services/
      └─ core-service/
         ├─ pom.xml
         └─ src/
            ├─ main/
            │  ├─ java/com/concordia/cloudcowork/core/
            │  │  └─ CoreServiceApplication.java
            │  └─ resources/
            │     └─ application.yml
            └─ test/
               └─ java/com/concordia/cloudcowork/core/
                  └─ CoreServiceApplicationTests.java
```

不要提前创建 identity/workspace/document 的空目录。

## 2.4 填写根 `pom.xml`

路径：`D:\ConcordiaCloudCowork\pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.0.8</version>
        <relativePath/>
    </parent>

    <groupId>com.concordia.cloudcowork</groupId>
    <artifactId>concordia-cloud-cowork-parent</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <packaging>pom</packaging>

    <modules>
        <module>backend/services/core-service</module>
    </modules>

    <properties>
        <java.version>21</java.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>
</project>
```

## 2.5 填写 `core-service/pom.xml`

路径：`D:\ConcordiaCloudCowork\backend\services\core-service\pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>com.concordia.cloudcowork</groupId>
        <artifactId>concordia-cloud-cowork-parent</artifactId>
        <version>0.1.0-SNAPSHOT</version>
        <relativePath>../../../pom.xml</relativePath>
    </parent>

    <artifactId>core-service</artifactId>
    <name>core-service</name>

    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webmvc</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-validation</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>

        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-test</artifactId>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

## 2.6 填写启动类

```java
package com.concordia.cloudcowork.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class CoreServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(CoreServiceApplication.class, args);
    }
}
```

## 2.7 填写 `application.yml`

```yaml
spring:
  application:
    name: core-service

server:
  port: 8080

management:
  endpoints:
    web:
      exposure:
        include: health,info
```

## 2.8 填写最小测试

```java
package com.concordia.cloudcowork.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CoreServiceApplicationTests {

    @Test
    void exposesApplicationEntryPoint() {
        assertThat(CoreServiceApplication.class).isNotNull();
    }
}
```

这个测试只证明最初的 Maven/JUnit 骨架可用，不冒充集成测试。

## 2.9 配置 IDEA

1. `File → Project Structure → Project SDK` 选择 JDK 21。
2. `Settings → Build Tools → Maven → Runner` 的 JRE 选择 Project JDK。
3. 打开右侧 Maven 工具窗口，点击 Reload All Maven Projects。
4. 先运行 `CoreServiceApplicationTests`。
5. 再运行 `CoreServiceApplication.main()`。

Windows PowerShell 验证：

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

预期：

```text
status
------
UP
```

看到 `UP` 才进入第 3 关。若失败，此时不要启动数据库或 Nacos。

---

# 第 3 关：只启动 PostgreSQL

## 3.1 创建目录与文件

```text
deploy/
└─ compose/
   └─ local/
      ├─ compose.yml
      ├─ .env.example
      └─ .env
```

`compose.yml` 当前只写 PostgreSQL：

```yaml
name: concordia-cloud-cowork-local

services:
  postgres:
    image: postgres:18.6
    environment:
      POSTGRES_DB: concordia_cloud_cowork
      POSTGRES_USER: core_app
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
      POSTGRES_INITDB_ARGS: --encoding=UTF8 --auth-host=scram-sha-256
      TZ: UTC
    ports:
      - "15432:5432"
    volumes:
      - postgres_data:/var/lib/postgresql
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U core_app -d concordia_cloud_cowork"]
      interval: 5s
      timeout: 3s
      retries: 20
    restart: unless-stopped

volumes:
  postgres_data:
```

PostgreSQL 18 的 named volume 挂载点使用 `/var/lib/postgresql`。不要把数据库数据目录映射到 `/mnt/d`。

`.env.example`：

```dotenv
POSTGRES_PASSWORD=123456
```

复制为 `.env`，换成你自己的本地密码。即使 Git 还没建立，也不要把密码直接写进 Compose。

## 3.2 在 WSL 中启动

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
systemctl start docker
docker compose config
docker compose up -d
docker compose ps
```

`postgres` 状态变成 `healthy` 后执行：

```bash
docker compose exec postgres \
  psql -U core_app -d concordia_cloud_cowork \
  -c "select version(), current_database();"
```

Windows PowerShell 再验证跨 WSL 访问：

```powershell
Test-NetConnection localhost -Port 15432
```

预期 `TcpTestSucceeded : True`。这里使用主机端口 `15432`，避免与 Windows 上已有的 PostgreSQL `5432` 冲突；容器内部仍使用标准端口 `5432`。到这里 PostgreSQL 是通的，但 Java 尚未连接它。

---

# 第 4 关：让 Java 连接 PostgreSQL

## 4.1 只增加四个依赖

在 `core-service/pom.xml` 的 `<dependencies>` 内加入：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-flyway</artifactId>
</dependency>
<dependency>
    <groupId>org.flywaydb</groupId>
    <artifactId>flyway-database-postgresql</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
<dependency>
    <groupId>org.mybatis.spring.boot</groupId>
    <artifactId>mybatis-spring-boot-starter</artifactId>
    <version>4.0.0</version>
</dependency>
```

Reload Maven。此时不增加 Security、Nacos、Testcontainers 或任何业务代码。

## 4.2 创建 `application-local.yml`

路径：

```text
backend/services/core-service/src/main/resources/application-local.yml
```

内容：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:15432/concordia_cloud_cowork
    username: core_app
    password: ${POSTGRES_PASSWORD}
    hikari:
      maximum-pool-size: 10
      minimum-idle: 2
      connection-timeout: 3000
  flyway:
    enabled: true
    create-schemas: true
    default-schema: core
    schemas: core
    locations: classpath:db/migration

mybatis:
  configuration:
    map-underscore-to-camel-case: true

management:
  endpoint:
    health:
      show-details: always
```

## 4.3 修改 IDEA Run Configuration

给 `CoreServiceApplication` 增加环境变量：

```text
SPRING_PROFILES_ACTIVE=local
POSTGRES_PASSWORD=123456
```

重新启动应用，然后执行：

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health | ConvertTo-Json -Depth 5
```

通过标准：

- 总状态是 `UP`；
- `components.db.status` 是 `UP`；
- 日志中没有数据库认证错误；
- Flyway 没有迁移失败。

此时可以没有 SQL migration。下一阶段会创建真正的 `V001__create_identity_tables.sql`；不要创建无意义占位表。

---

# 第 5 关：最后才加入 Nacos

这一关的目的只是确认 Spring Boot / Spring Cloud Alibaba / Nacos 版本能够协作。当前只有一个 `core-service`，业务正确性不能依赖 Nacos 在线。

## 5.1 在现有 Compose 中加入 Nacos

在 `services.postgres` 后、`volumes` 前加入：

```yaml
  nacos:
    image: nacos/nacos-server:v3.1.1
    environment:
      MODE: standalone
      PREFER_HOST_MODE: hostname
      NACOS_AUTH_ENABLE: "false"
      NACOS_AUTH_IDENTITY_KEY: ${NACOS_AUTH_IDENTITY_KEY}
      NACOS_AUTH_IDENTITY_VALUE: ${NACOS_AUTH_IDENTITY_VALUE}
      NACOS_AUTH_TOKEN: ${NACOS_AUTH_TOKEN}
      JVM_XMS: 256m
      JVM_XMX: 512m
      JVM_XMN: 128m
    ports:
      - "18080:8080"
      - "18848:8848"
      - "19848:9848"
    volumes:
      - nacos_data:/home/nacos/data
      - nacos_logs:/home/nacos/logs
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:8848/nacos/v3/admin/core/state/readiness"]
      interval: 10s
      timeout: 5s
      retries: 20
      start_period: 60s
    restart: unless-stopped
```

在文件末尾原有的 `volumes` 中补两项：

```yaml
volumes:
  postgres_data:
  nacos_data:
  nacos_logs:
```

在 `.env` 与 `.env.example` 中增加：

```dotenv
NACOS_AUTH_IDENTITY_KEY=concordia-local-key
NACOS_AUTH_IDENTITY_VALUE=concordia-local-value
NACOS_AUTH_TOKEN=VGhpc0lzQUNvbmNvcmRpYUxvY2FsRGV2U2VjcmV0S2V5MDEyMzQ1Njc4OQ==
```

鉴权只为本机兼容性验证暂时关闭。Nacos 端口不得暴露到公网；共享环境必须开启鉴权并更换全部值。

## 5.2 启动 Nacos

WSL 中执行：

```bash
cd /mnt/d/ConcordiaCloudCowork/deploy/compose/local
docker compose up -d
docker compose ps
docker compose logs --tail=100 nacos
```

等待 Nacos 变为 `healthy`。Windows 浏览器打开：

```text
http://localhost:18080/index.html
```

## 5.3 给父 POM 增加版本管理

在根 `pom.xml` 的 `<properties>` 中增加：

```xml
<spring-cloud.version>2025.1.0</spring-cloud.version>
<spring-cloud-alibaba.version>2025.1.0.0</spring-cloud-alibaba.version>
```

在 `</properties>` 后、`</project>` 前增加：

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.cloud</groupId>
            <artifactId>spring-cloud-dependencies</artifactId>
            <version>${spring-cloud.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>com.alibaba.cloud</groupId>
            <artifactId>spring-cloud-alibaba-dependencies</artifactId>
            <version>${spring-cloud-alibaba.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

## 5.4 给 `core-service` 增加一个依赖

```xml
<dependency>
    <groupId>com.alibaba.cloud</groupId>
    <artifactId>spring-cloud-starter-alibaba-nacos-discovery</artifactId>
</dependency>
```

在 `application.yml` 的 `spring` 节点内补充：

```yaml
spring:
  application:
    name: core-service
  cloud:
    nacos:
      discovery:
        enabled: ${NACOS_DISCOVERY_ENABLED:false}
        server-addr: ${NACOS_SERVER_ADDR:localhost:18848}
```

注意：这是更新原有 `spring` 节点，不是再创建第二个同名 `spring` 节点。

## 5.5 做一次注册验证

IDEA Run Configuration 再增加：

```text
NACOS_DISCOVERY_ENABLED=true
NACOS_SERVER_ADDR=localhost:18848
```

启动 `core-service`。通过标准：

- 应用仍能正常启动；
- 数据库 health 仍为 `UP`；
- Nacos 控制台的服务列表出现 `core-service`；
- 重启 Nacos 后，`core-service` 能重新注册。

本地 `local` profile 默认启用服务注册；如果只想调试不依赖注册中心的业务代码，可以把 `NACOS_DISCOVERY_ENABLED` 临时改为 `false`。基础设施统一执行：

```bash
docker compose up -d
```

这里使用 `18848`/`19848` 作为 Windows 主机端口，是为了避开本机已有 Nacos 占用的 `8848`/`9848`；容器内部仍使用 Nacos 标准端口。

---

# 6. 今天结束前的检查表

- [ ] `CoreServiceApplicationTests` 通过。
- [ ] 不启动任何容器时，去掉 `local` profile 后空应用可以启动。
- [ ] PostgreSQL 容器为 `healthy`。
- [ ] Windows 可以连接 `localhost:15432`。
- [ ] 激活 `local` 后，Actuator 的 DB health 为 `UP`。
- [ ] Nacos 容器为 `healthy`。
- [ ] `core-service` 可以注册进 Nacos。
- [ ] 没有 Kafka、Redis、RocketMQ、Netty、搜索或文件存储依赖。

完成这些检查后，今天就停。不要继续创建八个空微服务。

# 7. 下一步是什么

下一份实施手册从真正的第一个业务纵向切片开始：

```text
V001 identity 表
  → 注册请求 DTO
  → application use case
  → domain 规则
  → MyBatis mapper
  → PostgreSQL
  → 集成测试
```

identity、workspace、document 先是 `core-service` 内有边界的模块。实时协作阶段再创建独立 Java `collaboration-service` 并引入 Netty；可靠异步事件阶段再用 Docker 启动 RocketMQ。

# 8. 失败时只提供这些信息

如果某关失败，记录：

1. 卡在第几关、哪一步；
2. 执行的命令或 IDEA Run Configuration；
3. 第一条 `Caused by` 或 Maven 第一条 `[ERROR]`；
4. `docker compose ps`；
5. 相关容器最后 100 行日志。

不要一次粘贴几千行日志，也不要在失败状态下继续下一关。

# 9. 版本依据

- [Spring Cloud Alibaba 2025.x 版本矩阵](https://sca.aliyun.com/en/docs/2025.x/overview/version-explain/)
- [Nacos 官方 Docker 项目](https://github.com/nacos-group/nacos-docker)
- [PostgreSQL 官方 Docker 镜像说明](https://github.com/docker-library/docs/blob/master/postgres/README.md)
