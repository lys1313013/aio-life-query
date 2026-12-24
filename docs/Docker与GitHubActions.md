# Docker 与 GitHub Actions

## 发布对象

[发布工作流](../.github/workflows/docker-publish.yml) 只发布 `<registry>/<namespace>/aio-life-query` 一个 linux/amd64 镜像，包含 Java 网关、MyBatis 查询执行层、发布清单与固定派生 SQL。部署主机无需生成额外配置文件或编译源码。

每次发布都有 `sha-<完整 commit SHA>` 标签和 CI 摘要中的不可变 digest。`main` 还更新 `latest`，`v*` 版本标签另外生成 SemVer 标签。生产建议固定到 digest。

## CI 检查

PR、`main` 推送、`v*` 标签和手动运行均执行检查。仅非 PR 的 `main` 或 `v*` 运行发布步骤。

1. Java 21 使用隔离 Redis 执行 `mvn verify`。要求有测试报告，无失败、错误和跳过。Python 检查模型、关系和列授权。
2. 从测试通过的 JAR 提取依赖、Spring Boot Loader、快照依赖和应用四层。构建运行镜像，在隔离 PostgreSQL 18 和 Redis 下验证健康检查、认证失败、审计权限、Java PID 1 和非 root 身份。
3. 使用相同 JAR、虚构用户、本地鉴权桩和隔离 PostgreSQL、Redis 验证全部数据集的真实 SQL、跨用户隔离、软删除、关联、金额、聚合、响应限制、只读权限和数据库时限。
4. 全部通过后 Buildx 发布镜像。工作流不会更新生产环境。真实业务后端鉴权和目标保存刷新按[本地验证入口](验证记录.md)另行验收。

测试 JAR 保留 1 天，测试报告和隔离运行日志保留 7 天。

## ACR 配置

独立 Query 仓库使用 `ALIYUN_ACR_REGISTRY`、`ALIYUN_ACR_NAMESPACE`、`ALIYUN_ACR_USERNAME`、`ALIYUN_ACR_PASSWORD` 四项 Actions Secrets。缺少任一项时发布失败。为匹配现有 ACR，Buildx 使用 `provenance: false` 和 `sbom: false`。部署主机只需要拉取权限。

## 部署

推荐与主仓库一起使用 `docker-compose-query.yml`，也可单独使用本仓库的 [deploy/compose.yml](../deploy/compose.yml)。两份编排共用项目名和审计卷，只选一份。均只启动一个 `aio-life-query`，复用已有后端、PostgreSQL 和 Redis。

按 [README](../README.md#运行环境变量) 注入后端鉴权 URL、共享服务密钥、Redis 和 `AIO_QUERY_DATABASE_URL`。连接使用[专用列级只读账号](../deploy/readonly-account.sql.example)。请从 Query 容器核实网络、DNS 和证书路径。不要使用业务后端的写账号。数据库账号默认只读，`statement_timeout` 建议设为 5 秒。

在独立 Query 仓库运行以下命令。

```bash
docker compose -f deploy/compose.yml config --quiet
docker compose -f deploy/compose.yml pull
docker compose -f deploy/compose.yml up -d --no-build
docker compose -f deploy/compose.yml ps
docker compose -f deploy/compose.yml exec -T aio-life-query wget -qO- http://127.0.0.1:45681/actuator/health
```

健康检查覆盖只读数据库连接和 Redis。再用有效凭据验证目录、一次明细和一次汇总，确认后端鉴权与业务列权限。只对外反代 `/api/v1/`、`/graphql` 和 `/mcp`。管理端点保留在容器回环地址。监控审计卷空间与保留期。

## 从多容器版本升级

本次调整不改变业务表、数据集版本、用户凭据或客户端请求。旧模型和派生 SQL 所需的列级 SELECT 授权可沿用。

1. 在切换前保留原 Compose、运行镜像 ID、环境配置和受保护的生成文件用于回滚。确认新的直连镜像已发布，`AIO_QUERY_DATABASE_URL` 从 Query 容器可达，并核对数据库对来源网络的限制。
2. 在旧编排目录执行 `docker compose -f deploy/compose.yml down`，使用主仓库时将文件换成 `docker-compose-query.yml`。不要加 `-v`，保留 `audit` 卷。本地开发使用原启动终端的 `Ctrl+C` 停止。
3. 更新到单容器编排，保留服务密钥、只读 URI、Redis、审计和代理配置。删除旧的引擎与连接器镜像、地址、回调密钥、元数据目录和组 ID 配置项。不要把旧文件中的密钥写入镜像或提交到 Git。
4. 按上方步骤启动并验收。若已先更新 Compose，可在确认该项目只含原 Query 组件后执行 `docker compose -f deploy/compose.yml up -d --no-build --remove-orphans` 清理同项目废弃容器。
5. 首次跨架构切换失败时恢复原编排、环境和镜像。确认切换完成且不再需要回滚后，按环境的保留策略清理旧密钥和生成文件。此后同架构版本可使用主仓库的 `scripts/update-query.sh`，它按已验证的镜像 ID 更新，失败时恢复之前的镜像和运行状态。
