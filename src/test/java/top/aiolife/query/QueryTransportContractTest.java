package top.aiolife.query;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class QueryTransportContractTest {
    private static final String TOKEN = "fixture";
    private static final String USER_ID = "9007199254740993";
    private static final String QUERY = "{timeRecords(where:{date:{_gte:\"2026-10-01\",_lt:\"2026-11-01\"}}){id}}";
    private static final String EXECUTE_PATH = "/api/v1/queries/execute";

    @Test
    void minimalTransportPreservesAuthorizationAndExamplesCompile() {
        // 仅加载 Query 的 Jackson 自动配置，使用实际 YAML，避免手工 mapper 隐藏配置迁移问题。
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(context -> verifyTransport(context.getBean(JsonMapper.class)));
    }

    private void verifyTransport(JsonMapper json) throws Exception {
        assertEquals("9007199254740993.01", json.readTree("9007199254740993.01").decimalValue().toPlainString());
        QueryCompiler compiler = new QueryCompiler(json);
        AccessClient access = mock(AccessClient.class);
        ExecutionStore store = mock(ExecutionStore.class);
        BoundedHttp http = mock(BoundedHttp.class);
        QueryAudit audit = mock(QueryAudit.class);
        QueryProperties properties = new QueryProperties(
                URI.create("http://auth"), URI.create("http://hasura"),
                "s".repeat(32), "w".repeat(32), Path.of("unused"));
        QueryService service = new QueryService(access, compiler, store, http, audit, properties, json);
        AccessClient.Access user = new AccessClient.Access(
                USER_ID, "aio-life-query", "fixture", "login", Long.MAX_VALUE);

        doReturn(user).when(access).evaluate(TOKEN);
        when(store.acquire(user.userId())).thenReturn(mock(ExecutionStore.Lease.class));
        when(store.issue(eq(user), anyString(), any())).thenReturn("ticket");
        when(http.post(any(), anyMap(), any(), anyInt(), anyInt())).thenReturn(
                new BoundedHttp.Response(200,
                        json.readTree("{\"data\":{\"timeRecords\":[{\"id\":9007199254740993}]}}")));

        MockMvc rest = MockMvcBuilders.standaloneSetup(new QueryController(service, properties))
                .setControllerAdvice(new QueryErrors())
                .addFilters(new RequestBoundaryFilter())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(json))
                .build();
        assertRestRequestContract(rest, json);

        when(access.evaluate(TOKEN)).thenThrow(QueryException.denied());
        rest.perform(restRequest(json, EXECUTE_PATH, Map.of("query", QUERY)))
                .andExpect(status().isForbidden());
        doReturn(user).when(access).evaluate(TOKEN);

        assertMinimalMcpRequest(service, json);
        assertCurrentExamplesCompile(compiler, json);
    }

    private void assertRestRequestContract(MockMvc rest, JsonMapper json) throws Exception {
        rest.perform(restRequest(json, EXECUTE_PATH, Map.of("query", QUERY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rscode").isString())
                .andExpect(jsonPath("$.rscode").value("0"))
                .andExpect(jsonPath("$.result").hasJsonPath())
                .andExpect(jsonPath("$.result").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.rowCount").isNumber())
                .andExpect(jsonPath("$.data.result.timeRecords[0].id").isString())
                .andExpect(jsonPath("$.data.result.timeRecords[0].id").value(USER_ID));

        for (String obsoleteField : List.of("domain", "schemaVersion", "policyVersion", "operationName")) {
            rest.perform(restRequest(json, EXECUTE_PATH, Map.of("query", QUERY, obsoleteField, "old")))
                    .andExpect(status().isBadRequest());
        }

        rest.perform(restRequest(json, "/api/v1/queries/validate",
                        Map.of("query", QUERY, "expectedRelease", "old")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.rscode").value("SCHEMA_CHANGED"));
    }

    private MockHttpServletRequestBuilder restRequest(JsonMapper json, String path,
                                                      Map<String, Object> body) throws Exception {
        return post(path)
                .header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body));
    }

    private void assertMinimalMcpRequest(QueryService service, JsonMapper json) throws Exception {
        QueryMcpConfiguration configuration = new QueryMcpConfiguration();
        var protocolJson = configuration.queryMcpJsonMapper(json);
        var transport = configuration.queryMcpTransport(protocolJson);
        var server = configuration.queryMcpServer(transport, service, json, protocolJson);
        try {
            MockMvc mcp = MockMvcBuilders.routerFunctions(
                    configuration.queryMcpRouter(transport, server)).build();
            Map<String, Object> request = Map.of(
                    "jsonrpc", "2.0", "id", 1, "method", "tools/call",
                    "params", Map.of("name", "aio_query_execute", "arguments", Map.of("query", QUERY)));

            mcp.perform(post("/mcp")
                            .requestAttr(McpAccessFilter.TOKEN_ATTRIBUTE, TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                            .content(json.writeValueAsBytes(request)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.result.isError").value(false))
                    .andExpect(jsonPath("$.result.content[0].type").value("text"))
                    .andExpect(jsonPath("$.result.structuredContent.rscode").isString())
                    .andExpect(jsonPath("$.result.structuredContent.rscode").value("0"))
                    .andExpect(jsonPath("$.result.structuredContent.data.result.timeRecords[0].id").isString())
                    .andExpect(jsonPath("$.result.structuredContent.data.result.timeRecords[0].id").value(USER_ID));
        } finally {
            server.close();
        }
    }

    private void assertCurrentExamplesCompile(QueryCompiler compiler, JsonMapper json) throws Exception {
        int compiledExamples = 0;
        try (var paths = Files.list(Path.of("examples"))) {
            List<Path> examples = paths.filter(path -> path.toString().endsWith(".json")).toList();
            for (Path example : examples) {
                JsonNode body = json.readTree(example.toFile());
                if (body.has("params")) {
                    body = body.path("params").path("arguments");
                }
                if (!body.has("query")) {
                    continue;
                }

                String filename = example.getFileName().toString();
                QueryCompiler.Request resolved;
                if (filename.equals("graphql-query.json") || filename.equals("sleep-before-midnight.json")) {
                    resolved = compiler.graphqlRequest(json.treeToValue(body, QueryCompiler.GraphqlRequest.class));
                } else {
                    resolved = compiler.resolve(json.treeToValue(body, QueryCompiler.QueryRequest.class));
                }
                compiler.compile(resolved);
                compiledExamples++;
            }
        }
        assertEquals(10, compiledExamples);
    }
}
