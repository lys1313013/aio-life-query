package top.aiolife.query;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.util.ToolInputValidator;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

@Configuration
public class QueryMcpConfiguration {
    private static final String TOKEN = "bearer";

    @Bean JacksonMcpJsonMapper queryMcpJsonMapper(JsonMapper json) {
        // MCP 能力字段可向前扩展；业务请求仍使用原来的严格 JsonMapper。
        return new JacksonMcpJsonMapper(json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());
    }

    @Bean WebMvcStatelessServerTransport queryMcpTransport(JacksonMcpJsonMapper protocolJson) {
        return WebMvcStatelessServerTransport.builder().messageEndpoint("/mcp")
                .jsonMapper(protocolJson)
                .contextExtractor(request -> {
                    Object token = request.servletRequest().getAttribute(McpAccessFilter.TOKEN_ATTRIBUTE);
                    if (!(token instanceof String value)) throw QueryException.denied();
                    return McpTransportContext.create(Map.of(TOKEN, value));
                }).build();
    }

    @Bean(destroyMethod = "close") McpStatelessSyncServer queryMcpServer(
            WebMvcStatelessServerTransport transport, QueryService service, JsonMapper json,
            JacksonMcpJsonMapper protocolJson) {
        var queryProperties = Map.<String, Object>of(
                "query", Map.of("type", "string", "minLength", 1, "maxLength", 32768,
                        "description", "唯一的只读 GraphQL query，可省略操作名称；数据集由根字段推导"),
                "variables", Map.of("type", "object", "description", "查询使用变量时提供"),
                "expectedRelease", Map.of("type", "string", "minLength", 1,
                        "description", "可选，来自数据集详情 releaseId；版本不匹配时拒绝执行"));
        var required = List.of("query");
        return McpServer.sync(transport).serverInfo("aio-life-query", "0.1.0")
                // 工具处理器执行 SDK 的 Schema 校验，将校验失败包装为 Query 的结构化业务错误。
                .validateToolInputs(false)
                .jsonMapper(protocolJson)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .instructions("按需发现数据集并读取目标结构，随后执行只读 GraphQL。已读结构可复用；validate 仅用于复杂查询预检或排错。身份只由 HTTP Bearer 凭据确定。")
                .tools(List.of(
                        tool("aio_query_list_datasets", "读取当前用户可用的数据集目录", Map.of(), List.of(), json,
                                (token, args) -> service.catalog(token, null)),
                        tool("aio_query_describe_dataset", "读取数据集字段、GraphQL SDL、版本和限制",
                                Map.of("name", Map.of("type", "string", "enum", QueryDatasets.all().stream().map(QueryDatasets.Dataset::name).toList())), List.of("name"), json,
                                (token, args) -> service.catalog(token, (String) args.get("name"))),
                        tool("aio_query_validate", "预检单数据集只读查询；执行时仍重新检查权限", queryProperties, required, json,
                                (token, args) -> service.validate(token, request(json, args))),
                        tool("aio_query_execute", "执行当前用户的生活记录明细或汇总查询", queryProperties, required, json,
                                (token, args) -> service.execute(token, request(json, args)))))
                .build();
    }

    @Bean RouterFunction<ServerResponse> queryMcpRouter(WebMvcStatelessServerTransport transport,
                                                       McpStatelessSyncServer server) {
        return transport.getRouterFunction();
    }

    private static QueryCompiler.QueryRequest request(JsonMapper json, Map<String, Object> args) {
        try { return json.convertValue(args, QueryCompiler.QueryRequest.class); }
        catch (IllegalArgumentException | JacksonException error) { throw QueryException.invalid(); }
    }

    private static McpStatelessServerFeatures.SyncToolSpecification tool(String name, String description,
            Map<String, Object> properties, List<String> required, JsonMapper json,
            BiFunction<String, Map<String, Object>, Object> call) {
        var schema = Map.<String, Object>of("type", "object", "properties", properties,
                "required", required, "additionalProperties", false);
        var tool = McpSchema.Tool.builder(name, schema).description(description)
                .annotations(new McpSchema.ToolAnnotations(null, true, false, true, false, false)).build();
        return new McpStatelessServerFeatures.SyncToolSpecification(tool, (context, request) -> {
            Map<String, Object> output;
            boolean failed = false;
            try {
                var args = request.arguments() == null ? Map.<String, Object>of() : request.arguments();
                if (ToolInputValidator.validate(tool, args, true, McpJsonDefaults.getSchemaValidator()) != null) {
                    throw QueryException.invalid();
                }
                var token = context.get(TOKEN);
                if (!(token instanceof String value)) throw QueryException.denied();
                output = QueryController.success(call.apply(value, args));
            } catch (QueryException error) {
                failed = true; output = Map.of("rscode", error.code(), "result", error.getMessage());
            } catch (RuntimeException error) {
                failed = true; output = Map.of("rscode", "UPSTREAM_UNAVAILABLE", "result", "查询依赖不可用");
            }
            try {
                var text = McpSchema.TextContent.builder(json.writeValueAsString(output)).build();
                return new McpSchema.CallToolResult(List.of(text), failed, output, null);
            } catch (JacksonException error) { throw new IllegalStateException("MCP result serialization failed"); }
        });
    }
}
