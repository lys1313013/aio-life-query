# AIO Life Query

AIO Life 的独立只读查询服务。Java 21、Spring Boot 4.2.0、GraphQL Java 和 MyBatis 在一个进程内完成鉴权接入、查询校验和 PostgreSQL 18+ 读取。Web 查询工作台、目标自动进度和 MCP 客户端继续使用 REST、GraphQL HTTP 和 MCP。服务不接受原始 SQL，不提供写入或大模型调用。

[业务后端](https://github.com/lys1313013/aio-life-server)负责用户身份和业务权限。Query 独立部署，复用已有 Redis 和 PostgreSQL，使用自己的连接池及列级只读账号。

| 文档 | 用途 |
| --- | --- |
| [Docker 与 GitHub Actions](docs/Docker与GitHubActions.md) | 镜像发布、Secrets、Compose 部署与升级 |
| [验证记录](docs/验证记录.md) | 当前验收入口和按日期保存的历史结果 |
| [Codex 本地验证](docs/Codex本地验证.md) | 历史客户端验收与重新验收方法 |

## 环境与启动

容器启动只需 Shell、Docker Compose 和 ACR 拉取权限，无需 Git 或 Python。本地启动需要 Bash、JDK 21、Maven 和 curl，隔离验收脚本另用 Python 3。启动前准备已启用 Query 鉴权的业务后端、Redis 和只读数据库账号。Query 不创建或迁移业务表。

### 运行环境变量

| 变量 | 默认值或配置要求 |
| --- | --- |
| `AIO_QUERY_PORT` | `45680`，对外 API 端口 |
| `AIO_QUERY_MANAGEMENT_PORT` / `AIO_QUERY_MANAGEMENT_ADDRESS` | `45681` / `127.0.0.1`，仅开放 health、info |
| `AIO_QUERY_ACCESS_URL` | `http://127.0.0.1:45678/api/internal/query/access/check-token`，独立 Compose 要求显式设置 |
| `AIO_QUERY_SERVICE_KEY` | 必填，至少 32 字符，与后端 `AIO_LIFE_QUERY_ACCESS_SERVICE_KEY` 相同 |
| `AIO_QUERY_DATABASE_URL` | 必填，带专用只读账号的 `postgresql://` URI |
| `AIO_QUERY_REDIS_HOST` / `AIO_QUERY_REDIS_PORT` / `AIO_QUERY_REDIS_PASSWORD` | `127.0.0.1` / `6379` / 空，独立 Compose 要求显式设置主机 |
| `AIO_QUERY_AUDIT_DIRECTORY` | 本机 `./artifacts/audit`，镜像 `/app/audit`，运行用户必须可写 |
| `AIO_QUERY_MCP_ALLOWED_ORIGINS` | 空，浏览器 MCP 接入时填写逗号分隔的精确可信 Origin |
| `AIO_QUERY_IMAGE_TAG` | 仅容器部署使用，默认 `latest`，指定版本使用 GitHub Actions 发布的 `sha-<完整提交号>` |

具体配置见 [application.yml](src/main/resources/application.yml) 和 [deploy/compose.yml](deploy/compose.yml)。配置文件、数据库凭据和 Token 不得提交。

### 只读连接

请按 [readonly-account.sql.example](deploy/readonly-account.sql.example) 核对业务表、专用账号与列级 SELECT 权限。已有符合要求的只读账号可直接沿用，无需业务库迁移。连接示例使用占位密码。

```dotenv
AIO_QUERY_DATABASE_URL='postgresql://aio_query_read:replace-me@127.0.0.1:5432/aio_life'
```

用户名和密码中的特殊字符按 URI 百分号编码。地址应从 Query 进程所在的主机或容器可达。跨主机生产连接使用 TLS，例如在 URI 末尾加 `?sslmode=verify-full&sslrootcert=%2Fcerts%2Fca.pem` 并只读挂载对应证书。仅接受 `sslmode`、`sslrootcert`、`sslcert`、`sslkey` 四种连接选项。

启动和健康检查验证 PostgreSQL 版本不低于 18、账号非超级用户、默认和当前事务只读、`statement_timeout` 为正值且不超过 5 秒。部署者还需核对列授权。HikariCP 每个实例最多使用 10 个连接，最小空闲数为 0，等待取连接最多 3 秒。MyBatis 每次执行使用独立只读会话，不缓存业务结果。

### 本地启动整套 Query

1. 准备可从本机访问的 PostgreSQL 18+ 和 Redis。在本仓库的 `.env.local` 保存上面的 `AIO_QUERY_DATABASE_URL`，建议文件权限 `600`。已导出的环境变量优先。文件按单行 `名称=值` 读取，支持单、双引号，不执行命令或变量替换。旧示例的数据库和 Redis 主机名 `host.docker.internal` 会转为 `127.0.0.1`。
2. 在主仓库执行 `./start.sh`，根脚本向网关和业务后端注入同一服务密钥并调用[本仓库入口](start.sh)。已有后端时，确认它启用了 `AIO_LIFE_QUERY_ACCESS_ENABLED=true`，在终端导出与后端一致的 `AIO_QUERY_SERVICE_KEY` 或 `AIO_LIFE_QUERY_ACCESS_SERVICE_KEY` 后，在本仓库执行 `./start.sh`。
3. 等待终端显示「Query 已就绪」。按 `Ctrl+C` 停止并释放启动锁。审计默认写入 `artifacts/audit/`，可通过 `AIO_QUERY_AUDIT_DIRECTORY` 指定目录。旧版 Docker 审计卷原样保留，不会自动迁移。如旧启动器仍在运行，请先在原终端停止它。

两种入口每次都用 Maven 的 `local-start` 配置清理独立构建目录并编译当前工作区源码，再由本机 Java 运行 `.cache/local-build/aio-life-query.jar`。可通过 `AIO_QUERY_JAVA_HOME` 或 `JAVA_HOME` 指定 JDK 21。构建或启动失败直接退出，不使用已有 JAR 或 Query 镜像。启动不需要 Docker 或 ACR 权限，首次构建可能需要下载 Maven 依赖。

鉴权默认访问本机后端的 `SERVER_PORT`（默认 `45678`），可用 `AIO_QUERY_ACCESS_URL` 覆盖。Redis 默认复用后端的 `AIO_LIFE_REDIS_HOST/PORT/PASSWORD`，Query 同名配置优先。网关日志直接输出到终端。

如果已获准通过 SSH 访问数据库主机的回环地址，且该地址对 Query 角色要求 SCRAM 认证，可在本机 `.env.local` 中添加 `AIO_QUERY_DATABASE_SSH=true`。URI 仍使用只读账号，目标须为 `AIO_LIFE_SERVER_IP` 对应主机的 `5432` 端口。OpenSSH 严格校验已知主机密钥，以环境变量 `AIO_LIFE_SERVER_USER` 指定的账号认证，支持 SSH 密钥或已有的 `AIO_LIFE_SERVER_PASSWORD`。优先使用只允许转发至 `127.0.0.1:5432` 的专用 SSH 账号。

启用后，启动器用 Maven `local-ssh` 配置加载 Unix 套接字驱动，创建仅当前用户可访问的临时套接字。SSH 加密跨机流量，保留 URI 的 PostgreSQL TLS 选项。隧道创建失败时启动终止，退出时清理隧道。单独导出 `AIO_QUERY_DATABASE_URL` 会忽略文件中的 SSH 开关，如需同时使用请一并导出开关。

### 本机运行网关

若通过 IDE 或 `mvn spring-boot:run` 启动，请自行注入服务密钥、只读连接和 Redis 配置。Maven 不会自动加载 `.env.local`。

默认 API 为 `http://127.0.0.1:45680`，管理端点为 `http://127.0.0.1:45681/actuator/health`。Query 没有业务后端的 `/api` context-path。健康检查成功后仍需使用有效凭据验证数据集访问。

### 独立部署

按[部署与升级说明](docs/Docker与GitHubActions.md#部署)注入变量，执行以下命令。主仓库的 `docker-compose.yml` 统一管理网关、Web、后端和 Query，支持后端与 Query 分别蓝绿发布。以下命令仅用于本仓库独立部署，同一环境只使用一套编排。

```bash
docker compose -f deploy/compose.yml pull --policy always
docker compose -f deploy/compose.yml up -d --no-build --pull never --wait --wait-timeout 90
```

HTTPS 代理仅发布 `/api/v1/`、`/graphql` 和 `/mcp`。Compose 只将 `45680` 绑定到宿主回环地址。后端鉴权接口仅允许可信服务访问，跨主机内部通信使用 TLS。

## 权限链路

```mermaid
sequenceDiagram
    participant C as REST / GraphQL / MCP 客户端
    participant Q as aio-life-query
    participant A as AIO Life 后端
    participant D as PostgreSQL
    C->>Q: 查询和 Bearer Token / API Key
    Q->>A: 服务密钥 + 原 Bearer + 数据集
    A-->>Q: 用户 ID、角色、scope 与有效期
    Q->>Q: 限流、审计、校验查询、取得并发配额
    Q->>D: MyBatis 参数化只读查询
    D-->>Q: 当前用户的明细或汇总
    Q->>Q: 限制结果大小、校验结构和精度、审计
    Q-->>C: 完整结果
```

- 仅接受 `Authorization: Bearer ...` 指定的身份。网关调用 `POST /api/internal/query/access/check-token`，不解析 JWT，不缓存认证结果，不读取后端 Redis 登录会话。目录授权后展示已发布的数据集，描述和执行按数据集校验角色和 scope。MCP 另有传输层目录认证。Web 和移动端的页面锁独立生效。
- [QueryCompiler](src/main/java/top/aiolife/query/QueryCompiler.java) 根据发布的 SDL 校验文档和展开的变量。执行前检查凭据有效期。退出或撤销凭据会阻止后续请求，已获准的在途查询可以完成。
- [QuerySql](src/main/java/top/aiolife/query/mapper/QuerySql.java) 使用发布清单映射表、列和关系，筛选值、别名与分页参数均通过 MyBatis 绑定。每个根查询都强制 `user_id = 经后端验证的用户 AND is_deleted = 0`，用户传入的 `userId` 和 `isDeleted` 只能追加筛选。派生模型在聚合或去重前也按用户过滤。关系查询仅按需关联当前记录可见的数据。
- [QueryMapper](src/main/java/top/aiolife/query/mapper/QueryMapper.java) 通过专用账号读取数据。数据库、限流、结果校验或审计失败均不返回部分结果。Redis 只保存频率和并发配额。
- 审计按 UTC 日期写入 JSONL，记录身份、状态、版本、查询结构指纹与行数，不记录业务正文、变量、Token 或结果。目录权限为 `0700`，文件权限为 `0600`。持久卷需支持 POSIX 权限，运维负责保留期、采集与容量告警。

## 对外接口

| 接口 | 用途与响应 |
| --- | --- |
| `GET /api/v1/datasets` | 发现当前用户可用数据集 |
| `GET /api/v1/model-overview` | 模型页总览，一次向后端获取可描述模型的授权范围，返回图谱、搜索与摘要所需字段 |
| `GET /api/v1/datasets/{name}` | 读取 SDL、字段语义、版本、范围与限制 |
| `POST /api/v1/queries/validate` | 预检查询；执行时仍重新授权 |
| `POST /api/v1/queries/execute` | 同步执行明细或汇总 |
| `POST /graphql` | 受限 GraphQL HTTP，响应为 `data` / `errors` / `extensions` |
| `POST /mcp` | 无持久会话的 MCP Streamable HTTP |

REST 使用 `{ "rscode": "0", "result": null, "data": ... }`，与业务后端的数字 `code` 协议不同。失败同时使用 HTTP 状态与稳定错误码，如 `AUTH_REQUIRED`、`ACCESS_DENIED`、`SCHEMA_CHANGED`、`QUERY_LIMIT_EXCEEDED`、`UPSTREAM_QUERY_FAILED`。不要仅根据 HTTP 200 判断业务或 MCP 工具执行成功。

以下请求要求调用环境安全注入 `AIO_LIFE_TOKEN`，可以是登录 Token 或 API Key；`AIO_QUERY_URL` 是网关地址：

```bash
export AIO_QUERY_URL=http://127.0.0.1:45680

curl "$AIO_QUERY_URL/api/v1/datasets/time_record" \
  -H "Authorization: Bearer $AIO_LIFE_TOKEN"

curl "$AIO_QUERY_URL/api/v1/queries/execute" \
  -H "Authorization: Bearer $AIO_LIFE_TOKEN" \
  -H 'Content-Type: application/json' \
  --data-binary @examples/time-record-query.json
```

[examples/](examples/) 中的日期是固定示例，调用前按需调整。REST / MCP 查询仅 `query` 必填，支持匿名或唯一具名 query；`variables` 按需提供。数据集与操作名由查询推导，可用详情中的 `releaseId` 填写 `expectedRelease` 防止跨版本执行；不匹配时重新读取该数据集详情。旧 `domain/schemaVersion/policyVersion/operationName` 入参不再接受。目录只含摘要，字段、SDL、枚举、限制与示例在单数据集详情中按需读取。

### GraphQL HTTP

请求 JSON 包含 `query`，可选 `operationName`、`variables`；`extensions` 仅接受空对象或 `null`。支持匿名或单个命名 query，数据集由根字段推导并使用当前版本；此入口不接受 `expectedRelease`：

```bash
curl "$AIO_QUERY_URL/graphql" \
  -H "Authorization: Bearer $AIO_LIFE_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/graphql-response+json' \
  --data-binary @examples/graphql-query.json
```

成功时 `data` 包含根字段结果，`extensions` 包含 `queryId`、数据集、版本、行数与执行时间。失败时使用 `errors[].extensions.code`，失败时不返回部分数据。仅支持 POST JSON；SDL 通过带鉴权的数据集描述接口获取，不提供内省。

### MCP

当前使用 Java MCP SDK `2.2.0` 和 Spring AI `2.1.0` 的无会话 WebMVC Streamable HTTP 传输，入口为 `https://<query-host>/mcp`。客户端需要支持自定义 Bearer 请求头；没有 OAuth 登录跳转或 GET 常驻 SSE。每个 HTTP 请求重新认证，初始化或 session id 不能代替身份。

| 工具 | 参数 / 用途 |
| --- | --- |
| `aio_query_list_datasets` | `{}`，发现可用数据集 |
| `aio_query_describe_dataset` | `{ "name": "time_record" }`，读取 SDL、releaseId、字段和限制 |
| `aio_query_validate` | 与 REST 查询请求相同，可选预检，普通查询可直接执行 |
| `aio_query_execute` | 与 REST 查询请求相同，执行 |

客户端配置示意，凭据由客户端安全注入，不写入提示词、工具参数或版本库：

```json
{
  "mcpServers": {
    "aio-life-query": {
      "url": "https://<query-host>/mcp",
      "headers": { "Authorization": "Bearer <AIO_LIFE_TOKEN_OR_API_KEY>" }
    }
  }
}
```

HTTP 工具请求见 [mcp-tools-call.json](examples/mcp-tools-call.json)，发送时设置 `Content-Type: application/json` 和 `Accept: application/json, text/event-stream`。当前服务允许直接调用 `tools/list` / `tools/call`，也支持 `initialize` 握手；初始化夹具使用协议 `2025-06-18`。

成功结果同时提供文本 `content` 和 `structuredContent`，后者使用 REST 信封；业务失败为 `isError=true`，认证失败返回 HTTP 401/403。默认拒绝带 Origin 的 MCP 请求；浏览器接入需设置精确 Origin 白名单，并由 HTTPS 代理处理 CORS 和预检，不配置 `*`。

## 当前数据集

配套 Web 提供查询工作台和数据模型页面，接入方式见[页面说明](https://github.com/lys1313013/aio-life-front/blob/main/docs/data-query.md)。数据集描述接口还返回 `title/typeName/root/statsRoot`、字段 `label/graphqlType/nullable/sortable/aggregateFunctions/distinctFunctions` 和公开 `relations`；这些能力均从发布白名单派生，不暴露物理表、派生 SQL 或内部关系键。

2026-11-16：活动数据集使用当前 `event_record` 表及日期字段 `eventDate`；阅读、影视和视频已移除旧 `fileId`/`coverFileId` 字段，图片关联由业务文件绑定接口负责。

2026-11-17：`event_record.event_date` 由 `timestamp` 改为 `date`，`eventDate` 按 `YYYY-MM-DD` 参与范围筛选，不再接受带时分秒的值。

完整字段、类型和语义以 [datasets.json](src/main/resources/datasets.json) 及描述接口返回的 SDL 为准，避免在客户端硬编码字段目录。模型页总览复用同一发布定义，顶层 `fields` 为字段名到中文名的映射，`relations` 仅包含关联标签、类型名及对外字段名列表。后端内部 `check-token` 接受 `dataset=model_overview`，返回专用角色 `ai_query_model_overview` 和本次允许描述的读取 scopes。网关只输出匹配 scope 的模型，总览请求单独限流和审计。先更新业务后端，再更新网关和 Web。

| 数据集 | domain | releaseId | 明细 / 汇总根字段 | 日期范围字段 |
| --- | --- | --- | --- | --- |
| `time_record` | `time` | `time-record-v5` | `timeRecords` / `timeRecordStats` | `date` |
| `exercise_record` | `exercise` | `exercise-record-v4` | `exerciseRecords` / `exerciseRecordStats` | `exerciseDate` |
| `read_record` | `reading` | `read-record-v5` | `readRecords` / `readRecordStats` | `createdAt`、`startDate`、`finishDate` |
| `movie` | `movie` | `movie-v5` | `movies` / `movieStats` | `createdAt`、`startDate`、`finishDate` |
| `movie_ranking` | `movie_ranking` | `movie-ranking-v1` | `movieRankingEntries` / `movieRankingStats` | 无 |
| `b_video` | `video` | `b-video-v5` | `bVideos` / `bVideoStats` | `createdAt`、`lastWatched` |
| `income_month` | `income` | `income-month-v2` | `incomeMonths` / `incomeMonthStats` | `month`（自然月第一天） |
| `event_record` | `event` | `event-record-v1` | `eventRecords` / `eventRecordStats` | `eventDate` |

有日期范围字段的数据集每次至少为其中一个字段提供 `_gte` / `_lt` 半开区间，最长 366 天。日期使用 `YYYY-MM-DD`；DATETIME 还接受无时区的 `YYYY-MM-DDTHH:mm:ss`，按数据库本地时间比较。按 `finishDate` 与按 `createdAt` 查询含义不同，范围条件不会自动应用到其他日期字段。`movie_ranking` 覆盖全部观看历史，需用 `rankingListKey._eq` 指定榜单。

每个查询只允许一个操作、一个根字段。支持已发布字段的别名、变量、筛选和排序；不支持 fragment、directive、内省、mutation、subscription、批量请求、逻辑 OR、`groupBy`、模糊搜索或任意跨表查询。明细使用 `limit/offset` 分页，默认按第一个范围字段降序，没有范围字段时默认按 `id` 升序。未指定 ID 排序时追加 `id: Asc`。

| 限制 | 当前值 |
| --- | --- |
| 查询文档 / HTTP 请求 / 结果数据 | 32 KiB / 64 KiB / 1,000,000 字节 |
| 明细行数 / offset | 默认 100、最多 1,000 / 最大 10,000 |
| 排序项 | 最多 3 项，每项 1 个字段；关系字段不支持排序 |
| 并发 / 频率 | 每用户 2、全局 10 / 每用户每分钟 30 次 |
| 授权接口超时 | 3 秒，包含正文读取 |
| PostgreSQL 执行时限 | 只读账号 `statement_timeout=5000`，5 秒 |

所有 ID、BIGINT、金额和汇总数值以字符串返回；其他字段以 SDL 和实际 JSON 为准，空集 `sum` 为 `null`，`pagesInfo` 是 JSON 对象/数组。时迹 `startMinute/endMinute` 为当天分钟数，阅读与影视同名字段为日期时间；视频时长为秒，时迹和活动时长为分钟，票价为元。运动 `count` 是记录条数，`exerciseCount` 应按运动类型分别统计。数值汇总支持 `sum/max/min`；时迹额外支持 `date { countDistinct }` 按日期去重。月收入模型按用户、收入类型和自然月汇总 `income.gross_amount`（未减税额），可用 `monthlyAmount { max }` 求最高单月金额。

没有取消接口，HTTP 停止等待不保证数据库立即停止，执行时间由数据库时限约束。

### 按分类名称查询时迹

时迹明细可选取 `category { id name }`，明细和汇总都支持 `where.category.id/name._eq`。示例见 [sleep-before-midnight.json](examples/sleep-before-midnight.json)，发送到 `/graphql`。其中 `startMinute = 0` 只说明片段从零点开始，不能据此推断实际入睡时间。

分类名称按当前用户覆盖后的有效名称匹配，同名分类均可匹配；公共分类保留公共 ID。停用分类保留历史元数据，删除、缺失或其他用户私有分类返回 `category: null`。关系来自 [relationships.json](src/main/resources/relationships.json) 和[固定派生 SQL](src/main/resources/sql/time-record-category.sql)，无需创建数据库视图，没有独立公开根查询。

目标自定义查询的三个配置示例为 [俯卧撑](examples/goal-pushups.json)、[零点在睡觉](examples/goal-sleep.json)、[最高单月工资](examples/goal-salary.json)。这些是业务目标请求，使用 `progressQuery` 等字段，不能直接发到 `/graphql`；预览与刷新通过业务后端完成。完整契约见[共同文档](https://github.com/lys1313013/aio-life/blob/main/docs/目标自定义查询进度.md)。运行 `python3 scripts/test_goal_progress.py` 可对隔离 PostgreSQL 及业务目标保存刷新进行联合验收；使用本地授权桩，不代表生产鉴权验收。

`movie_ranking` 数据集沿用影视 `movie.read` 权限，支持用户已完成观看的豆瓣影视作品。单个榜单期次内每部作品只计一次，未填看完日期也计入。`publisherCode._eq` 默认是 `douban`，`editionKey._eq` 默认是 `current`，可显式指定其他发布方或期次。Top 250 目标填写 `query { progress: movieRankingStats(where: { rankingListKey: { _eq: "movie_top250" } }) { count } }`，取值路径为 `progress.count`。

已执行过 [Top 250 增量列级授权](deploy/grant-movie-top250.sql) 的环境可沿用原授权。升级后将已有 Top 250 目标的查询替换为上面的写法，执行预览并保存。

### 按运动类型、收入类型名称查询

运动明细可选取 `exerciseType { id name }`，明细与汇总支持 `where.exerciseType.name._eq`；月收入明细可选取 `incomeType { id name }`，明细与汇总支持 `where.incomeType.name._eq`。名称通过服务端固定派生关系查询，客户端只提交名称字符串，不查字典或转换 ID。对应发布版本为 `exercise-record-v4`、`income-month-v2`。

名称采用当前用户的有效字典标签。公共只读类型使用公共名称，其他公共类型允许当前用户覆盖；停用类型保留历史名称。删除、缺失、其他用户及错误字典域的类型关系返回 `null`，名称筛选不会匹配它们。同名类型均可匹配；月收入仍按原类型与自然月分组，不合并同名类型，也不改变税前金额口径。关系没有独立字典根查询。

已有只读账号使用 `psql -v query_role=实际只读角色 -f deploy/grant-type-relations.sql` 增加 `user_dict_data` 的列级 SELECT；新账号见 [readonly-account.sql.example](deploy/readonly-account.sql.example)。这次不新增业务表或数据库视图，不需要 Flyway 结构迁移。

分类专项验证需要先构建 Query JAR，再运行 `python3 scripts/test_category_relationship.py`。PostgreSQL 仅支持 18+。此脚本使用本地授权桩，不能代替真实后端授权验收。

## 构建与本地验证

按影响范围选择命令。Java 集成测试使用 `127.0.0.1` 上的隔离无密码 Redis，未设置测试端口时跳过 Redis 集成测试。运行时脚本使用临时 PostgreSQL 18 和 Redis 容器。

```bash
# 只验证本地启动脚本的配置传递、构建失败和清理，使用命令桩
python3 -B -m unittest discover -s tests -p 'test_local_start.py'

# 端口指向专用的测试 Redis
AIO_QUERY_TEST_REDIS_PORT=6379 mvn -B -ntp verify -DfailIfNoTests=true
python3 -B -m unittest discover -s tests -p 'test_*.py'

# 以下三个脚本使用已构建的 Query JAR 和本地鉴权桩
python3 scripts/test_runtime_images.py
python3 scripts/test_category_relationship.py
python3 scripts/test_goal_progress.py

# 真实业务后端鉴权，脚本自行打包 Query
bash scripts/test_e2e.sh
```

目标进度测试需要相邻的 `aio-life-server`。完整授权测试默认使用同一仓库，可通过 `AIO_LIFE_SOURCE` 指定路径。它在临时 PostgreSQL 中执行后端 Flyway 迁移和只读授权，使用隔离 Redis、MinIO 及动态端口，可用 `AIO_QUERY_TEST_GATEWAY_PORT` 指定网关端口。报告在两个仓库的 `target/surefire-reports/`，网关日志在后端 `target/query-e2e/`。覆盖范围见[验证记录](docs/验证记录.md)。

## 维护数据集

修改发布能力时，同步 [datasets.json](src/main/resources/datasets.json)、[relationships.json](src/main/resources/relationships.json)、[派生 SQL](src/main/resources/sql/)、版本、示例、测试和所需列级授权。清单和 SQL 随 JAR 发布，无需在部署主机生成文件。新增关系只公开指定字段，不能通过模型总览或 SDL 暴露内部 SQL、表名或数据库凭据。
