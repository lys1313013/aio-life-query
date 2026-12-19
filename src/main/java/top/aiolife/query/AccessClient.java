package top.aiolife.query;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Component
public class AccessClient {
    private final BoundedHttp http;
    private final QueryProperties properties;
    public AccessClient(BoundedHttp http, QueryProperties properties) { this.http = http; this.properties = properties; }
    public record Access(String userId, String appId, String credentialId, String credentialType, long expiresAt) {}

    public Access evaluate(String token) { return evaluate(token, "time_record"); }

    public Access evaluate(String token, String dataset) {
        var definition = "catalog".equals(dataset) ? null : QueryDatasets.named(dataset);
        String role = definition == null ? "ai_query_catalog" : definition.role();
        String scope = definition == null ? "query.catalog" : definition.scope();
        var data = decision(token, definition == null ? dataset : definition.accessDataset(), role);
        if (data.path("scopes").size() != 1 || !scope.equals(data.path("scopes").get(0).stringValue(null))) {
            throw QueryException.denied();
        }
        return access(data);
    }

    public record ModelAccess(Access user, Set<String> scopes) {}

    public ModelAccess modelAccess(String token) {
        var data = decision(token, "model_overview", "ai_query_model_overview");
        var scopes = new HashSet<String>();
        for (JsonNode scope : data.path("scopes")) {
            if (!scope.isString() || scope.stringValue().isBlank()) throw QueryException.denied();
            scopes.add(scope.stringValue());
        }
        return new ModelAccess(access(data), Set.copyOf(scopes));
    }

    private JsonNode decision(String token, String accessDataset, String role) {
        if (token == null || token.isEmpty() || token.length() > 4096 || !token.matches("[!-~]+")) {
            throw new QueryException("AUTH_REQUIRED", 401, "需要 AIO Life 登录 Token 或 API Key");
        }
        var response = http.post(properties.accessUrl(), Map.of("X-AIO-Query-Service-Key", properties.serviceKey(),
                        "Authorization", "Bearer " + token), Map.of("dataset", accessDataset), 16384, 3);
        var body = response.body();
        if (response.status() == 401) throw new QueryException("AUTH_REQUIRED", 401, "AIO Life 凭据已失效");
        if (response.status() >= 500) throw new QueryException("UPSTREAM_UNAVAILABLE", 503, "AIO Life 认证服务不可用");
        String code = businessCode(body);
        if (response.status() != 200 || body == null || !"0".equals(code)) throw QueryException.denied();
        var data = body.path("data");
        if (!role.equals(data.path("role").asString("")) || !data.path("scopes").isArray()
                || !data.path("userId").asString("").matches("[0-9]{1,19}")
                || !"aio-life-query".equals(data.path("appId").asString(""))
                || !data.path("credentialId").asString("").matches("[a-f0-9]{32}")
                || !java.util.Set.of("login", "api_key").contains(data.path("credentialType").asString(""))
                || data.path("expiresAt").asLong(0L) <= Instant.now().getEpochSecond()) throw QueryException.denied();
        return data;
    }

    private Access access(JsonNode data) {
        return new Access(data.path("userId").asString(""), data.path("appId").asString(""), data.path("credentialId").asString(""),
                data.path("credentialType").asString(""), data.path("expiresAt").asLong(0L));
    }
    private String businessCode(JsonNode body) {
        if (body == null || !body.isObject()) return null;
        JsonNode code = body.get("code");
        if (body.has("rscode") || code == null || !code.isIntegralNumber() || !code.canConvertToInt())
            throw QueryException.denied();
        return code.asString("");
    }
}
