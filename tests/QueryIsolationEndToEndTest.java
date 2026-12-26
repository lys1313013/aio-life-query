package top.aiolife.sso.query;

import cn.dev33.satoken.stp.StpUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import top.aiolife.AioLifeMain;
import top.aiolife.sso.mapper.UserMapper;
import top.aiolife.sso.pojo.entity.UserEntity;
import top.aiolife.sso.service.IApiKeyService;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 由 test_e2e.sh 仅安装到 Server 临时副本，复用真实 Spring、Sa-Token 与 Query JAR。 */
@EnabledIfEnvironmentVariable(named = "AIO_QUERY_E2E", matches = "1")
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(classes = AioLifeMain.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "aio.life.neo4j.enabled=false", "aio.life.query-access.enabled=true",
        "aio.life.query-access.service-key=fixture-service-key-at-least-32-characters"})
class QueryIsolationEndToEndTest {
    private static final String KEY = "fixture-service-key-at-least-32-characters";
    private static final long A = 9007199254740992L, B = A + 1;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Path audit = Path.of("target/isolation/audit").toAbsolutePath();
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired UserMapper users;
    @Autowired QueryAccessProperties access;
    @Autowired IApiKeyService apiKeys;
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    private Process gateway;
    private String base, tokenA, tokenB;

    @BeforeAll void start() throws Exception {
        for (long id : List.of(A, B)) {
            var user = new UserEntity();
            user.setId(id);
            user.setUsername("isolation_" + id);
            user.setNickname("回归测试");
            user.setRole("user");
            user.setIsDeleted(0);
            assertEquals(1, users.insert(user));
        }
        tokenA = login(A);
        tokenB = login(B);
        String gatewayPort = System.getenv("AIO_QUERY_TEST_GATEWAY_PORT");
        base = "http://127.0.0.1:" + gatewayPort;
        Files.createDirectories(audit.getParent());
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", System.getenv("AIO_QUERY_TEST_GATEWAY_JAR"));
        var env = process.environment();
        env.clear();
        env.put("SERVER_ADDRESS", "127.0.0.1");
        env.put("AIO_QUERY_PORT", gatewayPort);
        env.put("AIO_QUERY_MANAGEMENT_PORT", "0");
        env.put("AIO_QUERY_ACCESS_URL", serverUrl(QueryAccessController.INTERNAL_CHECK_TOKEN_PATH));
        env.put("AIO_QUERY_DATABASE_URL", System.getenv("AIO_QUERY_TEST_DATABASE_URL"));
        env.put("AIO_QUERY_REDIS_HOST", "127.0.0.1");
        env.put("AIO_QUERY_REDIS_PORT", System.getenv("AIO_LIFE_REDIS_PORT"));
        env.put("AIO_QUERY_SERVICE_KEY", KEY);
        env.put("AIO_QUERY_AUDIT_DIRECTORY", audit.toString());
        gateway = process.redirectErrorStream(true).redirectOutput(audit.resolveSibling("query.log").toFile()).start();
        for (int attempt = 0; attempt < 120; attempt++) {
            assertTrue(gateway.isAlive(), "Query 进程启动失败");
            try {
                if (send(base + "/api/v1/datasets", null, null).statusCode() == 401) return;
            } catch (IOException ignored) { /* 等待端口监听 */ }
            Thread.sleep(250);
        }
        fail("Query 未就绪");
    }

    private String login(long id) {
        return StpUtil.getStpLogic().createLoginSession(id);
    }

    @AfterAll void stop() throws Exception {
        if (gateway != null) {
            gateway.destroy();
            if (!gateway.waitFor(10, TimeUnit.SECONDS)) gateway.destroyForcibly().waitFor();
        }
        if (tokenA != null) StpUtil.logoutByTokenValue(tokenA);
        if (tokenB != null) StpUtil.logoutByTokenValue(tokenB);
    }

    @BeforeEach void resetQuota() {
        for (long id : List.of(A, B)) redis.delete("aioQuery:rate:v1:" + id);
    }

    enum Api {
        REST("/api/v1/queries/execute"), GRAPHQL("/graphql"), MCP("/mcp");
        final String path;
        Api(String path) { this.path = path; }
    }

    private String serverUrl(String path) {
        return "http://127.0.0.1:" + port + "/api" + path;
    }

    private HttpResponse<String> send(String url, String token, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (url.startsWith(serverUrl("/internal/"))) request.header("X-AIO-Query-Service-Key", KEY);
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> execute(Api api, String token, String query) throws Exception {
        var args = Map.of("query", query);
        return send(base + api.path, token, api == Api.MCP ? Map.of("jsonrpc", "2.0", "id", 7,
                "method", "tools/call", "params", Map.of("name", "aio_query_execute", "arguments", args)) : args);
    }

    private JsonNode envelope(Api api, HttpResponse<String> response, int status) {
        boolean tool = api == Api.MCP && status != 401 && status != 403;
        assertEquals(tool ? 200 : status, response.statusCode(), response.body());
        var body = json.readTree(response.body());
        if (!tool) return body;
        assertFalse(body.has("error"), response.body());
        assertEquals("2.0", body.path("jsonrpc").stringValue());
        assertEquals(7, body.path("id").intValue());
        var result = body.path("result");
        assertEquals(json.valueToTree(status != 200), result.path("isError"), response.body());
        assertEquals(1, result.path("content").size());
        var output = result.path("structuredContent");
        assertEquals(output, json.readTree(result.at("/content/0/text").stringValue()));
        return output;
    }

    private void rejected(Api api, HttpResponse<String> response, int status, String reason) {
        var body = envelope(api, response, status);
        assertFalse(body.has("data"), response.body());
        if (api == Api.GRAPHQL) {
            assertEquals(1, body.size());
            assertEquals(1, body.path("errors").size());
            assertEquals(reason, body.at("/errors/0/extensions/code").stringValue());
        } else {
            assertEquals(2, body.size());
            assertEquals(reason, body.path("rscode").stringValue(), response.body());
            assertTrue(body.path("result").isString());
        }
        for (String field : List.of("userId", "monthlyAmount", "ticketPrice", "A-private", "B-private", "queryId"))
            assertFalse(response.body().contains(field), field);
    }

    private String check(Api api, String token, String dataset, String query, JsonNode expected) throws Exception {
        var body = envelope(api, execute(api, token, query), 200);
        boolean graphql = api == Api.GRAPHQL;
        if (graphql) assertFalse(body.has("errors"), body.toString());
        else assertEquals("0", body.path("rscode").stringValue(), body.toString());
        var metadata = body.path(graphql ? "extensions" : "data");
        var data = graphql ? body.path("data") : metadata.path("result");
        assertEquals(json.createObjectNode().set("rows", expected), data, query);
        assertEquals(dataset, metadata.path("dataset").stringValue());
        assertEquals(expected.isArray() ? expected.size() : 1, metadata.path("rowCount").asInt(-1));
        String id = metadata.path("queryId").stringValue();
        assertNotNull(id);
        return id;
    }

    record Model(String dataset, String root, String stats, String date, String fields, String aggregate,
                 String relation) {
        String where() {
            return date == null ? "rankingListKey:{_eq:\"isolation\"}"
                    : date + ":{_gte:\"2026-02-01\",_lt:\"2026-04-01\"}";
        }
        String details(String filter) {
            return details(filter, "orderBy:{id:Asc}");
        }
        String details(String filter, String options) {
            return "{rows:" + root + "(where:{" + where() + filter + "}," + options + "){"
                    + "id userId isDeleted " + fields + "}}";
        }
        String statsQuery(String filter, String selection) {
            return "{rows:" + stats + "(where:{" + where() + filter + "}){count " + selection + "}}";
        }
    }

    static final Model EVENT = new Model("event_record", "eventRecords", "eventRecordStats", "eventDate",
            "title ticketPrice", "ticketPrice{sum min max} durationMinutes{sum}", null);
    static final List<Model> MODELS = List.of(
            new Model("time_record", "timeRecords", "timeRecordStats", "date",
                    "title durationMinutes category{id name}", "durationMinutes{sum} date{countDistinct}", "category"),
            new Model("exercise_record", "exerciseRecords", "exerciseRecordStats", "exerciseDate",
                    "description exerciseCount exerciseType{id name}", "exerciseCount{sum}", "exerciseType"),
            new Model("read_record", "readRecords", "readRecordStats", "createdAt", "title currentProgress", "", null),
            new Model("movie", "movies", "movieStats", "createdAt", "title status", "", null),
            new Model("b_video", "bVideos", "bVideoStats", "createdAt",
                    "title watchedDurationSeconds", "durationSeconds{sum} watchedDurationSeconds{sum}", null),
            EVENT,
            new Model("income_month", "incomeMonths", "incomeMonthStats", "month",
                    "month incomeTypeId monthlyAmount incomeType{id name}", "monthlyAmount{sum min max}", "incomeType"),
            new Model("movie_ranking", "movieRankingEntries", "movieRankingStats", null,
                    "title rank rankingListKey publisherCode editionKey", "", null));

    static Stream<Arguments> cases() {
        return MODELS.stream().flatMap(model -> Arrays.stream(Api.values())
                .flatMap(api -> Stream.of(A, B).map(id -> Arguments.of(model, api, id))));
    }

    private ObjectNode row(long uid, String id) {
        return json.createObjectNode().put("userId", Long.toString(uid)).put("id", id).put("isDeleted", 0);
    }

    private void relation(ObjectNode item, String key, int id, long uid) {
        int type = id % 100;
        String tag = uid == A ? "A" : "B";
        if (type == 1 && uid == B || type == 2 && uid == A) {
            item.putNull(key);
            return;
        }
        String name = type == 0 ? tag + "-override" : type == 3 ? "public" : tag + "-private";
        item.putObject(key).put("id", Integer.toString(id)).put("name", name);
    }

    private ArrayNode expectedRows(Model model, long uid) {
        boolean a = uid == A;
        var rows = json.createArrayNode();
        if ("income_month".equals(model.dataset)) {
            String[] amounts = a ? new String[]{"12.11", "31.33", "12.09", "13.09", "14.09"}
                    : new String[]{"23.12", "41.44", "23.09", "22.09", "24.09"};
            int index = 0;
            for (int type : List.of(8200, 8200, 8201, 8202, 8203)) {
                String month = index == 1 ? "2026-03-01" : "2026-02-01";
                var item = row(uid, uid + ":" + type + ":" + month).put("month", month)
                        .put("incomeTypeId", Integer.toString(type)).put("monthlyAmount", amounts[index++]);
                relation(item, "incomeType", type, uid);
                rows.add(item);
            }
        } else if ("movie_ranking".equals(model.dataset)) {
            for (int rank : List.of(1, a ? 2 : 3)) {
                rows.add(row(uid, Integer.toString(8300 + rank)).put("title", "public-" + rank).put("rank", rank)
                        .put("rankingListKey", "isolation").put("publisherCode", "douban").put("editionKey", "current"));
            }
        } else {
            for (int n = 1; n <= (a ? 3 : 4); n++) {
                int value = (a ? 10 : 20) + n;
                int type = (a ? List.of(8100, 8101, 8102) : List.of(8100, 8102, 8101, 8103)).get(n - 1);
                var item = row(uid, Integer.toString((a ? 7100 : 7200) + n));
                item.put("exercise_record".equals(model.dataset) ? "description" : "title", (a ? "A" : "B") + n);
                switch (model.dataset) {
                    case "time_record" -> item.put("durationMinutes", value);
                    case "exercise_record" -> item.put("exerciseCount", value);
                    case "read_record" -> item.put("currentProgress", value);
                    case "movie" -> item.put("status", n == 3 ? "in_progress" : "completed");
                    case "b_video" -> item.put("watchedDurationSeconds", value);
                    case "event_record" -> item.put("ticketPrice", value + ".09");
                    default -> throw new AssertionError(model);
                }
                if (model.relation != null) relation(item, model.relation, type, uid);
                rows.add(item);
            }
        }
        return rows;
    }

    private ObjectNode expectedStats(Model model, long uid, int count) {
        var result = json.createObjectNode().put("count", Integer.toString(count));
        boolean a = uid == A;
        String sum = a ? "36" : "90";
        switch (model.dataset) {
            case "time_record" -> {
                result.putObject("durationMinutes").put("sum", sum);
                result.putObject("date").put("countDistinct", "1");
            }
            case "exercise_record" -> result.putObject("exerciseCount").put("sum", sum);
            case "b_video" -> {
                result.putObject("durationSeconds").put("sum", a ? "300" : "400");
                result.putObject("watchedDurationSeconds").put("sum", sum);
            }
            case "event_record" -> {
                result.putObject("durationMinutes").put("sum", sum);
                result.putObject("ticketPrice").put("sum", a ? "36.27" : "90.36")
                        .put("min", a ? "11.09" : "21.09").put("max", a ? "13.09" : "24.09");
            }
            case "income_month" -> result.putObject("monthlyAmount").put("sum", a ? "82.71" : "133.83")
                    .put("min", a ? "12.09" : "22.09").put("max", a ? "31.33" : "41.44");
        }
        return result;
    }

    @ParameterizedTest(name = "{1} {2} {0}")
    @MethodSource("cases")
    void 双向明细统计分页及越权筛选(Model model, Api api, long uid) throws Exception {
        String token = uid == A ? tokenA : tokenB;
        var rows = expectedRows(model, uid);
        String queryId = check(api, token, model.dataset, model.details(""), rows);
        verifyAudit(queryId, uid, token, "login", model.dataset, rows.size());
        check(api, token, model.dataset, model.statsQuery("", model.aggregate), expectedStats(model, uid, rows.size()));
        check(api, token, model.dataset, model.details("", "orderBy:{id:Desc},limit:1,offset:1"),
                json.createArrayNode().add(rows.get(rows.size() - 2)));
        String firstId = rows.get(0).path("id").stringValue();
        check(api, token, model.dataset, model.details(",id:{_eq:\"" + firstId + "\"}"),
                json.createArrayNode().add(rows.get(0)));
        String other = ",userId:{_eq:\"" + (uid == A ? B : A) + "\"}";
        check(api, token, model.dataset, model.details(other), json.createArrayNode());
        check(api, token, model.dataset, model.statsQuery(other, ""),
                json.createObjectNode().put("count", "0"));
        check(api, token, model.dataset, model.details(",isDeleted:{_eq:1}"), json.createArrayNode());
        if (model.relation != null) {
            String filter = "," + model.relation + ":{name:{_eq:\"";
            var own = json.createArrayNode().add(rows.get(0));
            if ("income_month".equals(model.dataset)) own.add(rows.get(1));
            check(api, token, model.dataset, model.details(filter + (uid == A ? "A" : "B") + "-override\"}}"), own);
            check(api, token, model.dataset, model.details(filter + (uid == A ? "B" : "A") + "-private\"}}"),
                    json.createArrayNode());
        }
    }

    private void verifyAudit(String id, long uid, String token, String type, String dataset, int count) throws Exception {
        String credential = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        var entries = new ArrayList<JsonNode>();
        try (var files = Files.list(audit)) {
            for (Path file : files.sorted().toList()) {
                for (String line : Files.readAllLines(file)) {
                    assertFalse(line.contains(token) || line.contains("ticketPrice") || line.contains("private")
                            || line.contains("override") || line.contains("monthlyAmount") || line.contains("2026-02-01"));
                    if (line.contains(id)) entries.add(json.readTree(line));
                }
            }
        }
        assertEquals(2, entries.size());
        for (var entry : entries) {
            assertEquals(id, entry.path("queryId").stringValue());
            assertEquals(Long.toString(uid), entry.path("userId").stringValue());
            assertEquals(type, entry.path("credentialType").stringValue());
            assertEquals(credential, entry.path("credentialId").stringValue());
            assertEquals("aio-life-query", entry.path("appId").stringValue());
            assertEquals(dataset, entry.path("dataset").stringValue());
        }
        assertEquals("STARTED", entries.getFirst().path("event").stringValue());
        assertEquals("SUCCEEDED", entries.getLast().path("event").stringValue());
        assertEquals(count, entries.getLast().path("rowCount").asInt(-1));
    }

    @Test void 发布目录与回归矩阵一致() throws Exception {
        var response = send(base + "/api/v1/datasets", tokenA, null);
        assertEquals(200, response.statusCode());
        var body = json.readTree(response.body());
        assertEquals("0", body.path("rscode").stringValue());
        var names = new ArrayList<String>();
        for (var model : body.path("data")) names.add(model.path("name").stringValue());
        assertEquals(MODELS.stream().map(Model::dataset).sorted().toList(), names.stream().sorted().toList());
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 应用授权关闭时拒绝已发布模型(Api api) throws Exception {
        String query = EVENT.details("");
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        // Server 对所有活跃账号发布相同模型。此处仅切换隔离实例的真实应用白名单。
        var allowed = access.getAllowedApps();
        access.setAllowedApps(Set.of());
        try {
            rejected(api, execute(api, tokenA, query), 403, "ACCESS_DENIED");
        } finally {
            access.setAllowedApps(allowed);
        }
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
    }

    @Test void 后端对未发布数据集拒发角色() throws Exception {
        var response = send(serverUrl(QueryAccessController.INTERNAL_CHECK_TOKEN_PATH), tokenA, Map.of("dataset", "sys_user"));
        assertEquals(200, response.statusCode());
        var body = json.readTree(response.body());
        assertEquals(100400, body.path("code").intValue());
        assertTrue(body.path("data").isNull());
        var catalog = send(base + "/api/v1/datasets/sys_user", tokenA, null);
        rejected(Api.REST, catalog, 404, "DATASET_UNAVAILABLE");
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 匿名及未发布根字段拒绝(Api api) throws Exception {
        rejected(api, execute(api, null, EVENT.details("")), 401, "AUTH_REQUIRED");
        rejected(api, execute(api, tokenA, "{rows:sysUsers(where:{}){id}}"), 400, "QUERY_UNSUPPORTED");
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 撤销原会话后重新登录且另一用户不受影响(Api api) throws Exception {
        String query = EVENT.details("");
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        String old = tokenA;
        StpUtil.logoutByTokenValue(old);
        try {
            rejected(api, execute(api, old, query), 401, "AUTH_REQUIRED");
            check(api, tokenB, EVENT.dataset, query, expectedRows(EVENT, B));
        } finally {
            tokenA = login(A);
        }
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        rejected(api, execute(api, old, query), 401, "AUTH_REQUIRED");
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 撤销密钥后原密钥立即失效且另一用户不受影响(Api api) throws Exception {
        var key = apiKeys.generateApiKey(B, "isolation-" + api, 1);
        String query = EVENT.details("");
        var rows = expectedRows(EVENT, B);
        try {
            String id = check(api, key.getApiKey(), EVENT.dataset, query, rows);
            verifyAudit(id, B, key.getApiKey(), "api_key", EVENT.dataset, rows.size());
        } finally {
            apiKeys.removeById(key.getId());
        }
        rejected(api, execute(api, key.getApiKey(), query), 401, "AUTH_REQUIRED");
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        check(api, tokenB, EVENT.dataset, query, rows);
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 账号停用再恢复时同一凭据实时生效(Api api) throws Exception {
        String query = EVENT.details("");
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        assertEquals(1, db.update("UPDATE sys_user SET is_deleted=1 WHERE id=?", A));
        try {
            rejected(api, execute(api, tokenA, query), 401, "AUTH_REQUIRED");
            check(api, tokenB, EVENT.dataset, query, expectedRows(EVENT, B));
        } finally {
            assertEquals(1, db.update("UPDATE sys_user SET is_deleted=0 WHERE id=?", A));
        }
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
    }

    @ParameterizedTest @EnumSource(Api.class)
    void 审计首次和交付前写入失败均无数据(Api api) throws Exception {
        String query = EVENT.details("");
        check(api, tokenA, EVENT.dataset, query, expectedRows(EVENT, A));
        // 锁住目标表，在 STARTED 已落盘、只读查询正在等锁时将审计目录替换为文件。
        try (var lock = db.getDataSource().getConnection(); var statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE event_record IN ACCESS EXCLUSIVE MODE");
            var pending = CompletableFuture.supplyAsync(() -> {
                try { return execute(api, tokenA, query); }
                catch (Exception error) { throw new IllegalStateException(error); }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE usename='aio_query_read'
                        AND application_name='aio-life-query' AND wait_event_type='Lock'
                        AND query LIKE '%event_record%')
                    """, Boolean.class)) {
                assertTrue(System.nanoTime() < deadline, "未观测到 Query 只读连接等待事件表锁");
                Thread.sleep(20);
            }
            var saved = Files.move(audit, audit.resolveSibling("saved"));
            try {
                Files.createFile(audit);
                lock.rollback();
                rejected(api, pending.get(15, TimeUnit.SECONDS), 503, "AUDIT_UNAVAILABLE");
                rejected(api, execute(api, tokenB, query), 503, "AUDIT_UNAVAILABLE");
            } finally {
                Files.delete(audit);
                Files.move(saved, audit);
            }
        }
        check(api, tokenB, EVENT.dataset, query, expectedRows(EVENT, B));
    }
}
