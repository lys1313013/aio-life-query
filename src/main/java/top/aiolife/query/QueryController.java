package top.aiolife.query;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class QueryController {
    private final QueryService service;
    public QueryController(QueryService service) { this.service = service; }

    @ModelAttribute
    public void noCache(HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }

    @GetMapping("/api/v1/datasets")
    public Object list(@RequestHeader(value = "Authorization", required = false) String auth) { return success(service.catalog(bearer(auth), null)); }

    @GetMapping("/api/v1/model-overview")
    public Object modelOverview(@RequestHeader(value = "Authorization", required = false) String auth) {
        return success(service.modelOverview(bearer(auth)));
    }

    @GetMapping("/api/v1/datasets/{name}")
    public Object describe(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable String name) {
        return success(service.catalog(bearer(auth), name));
    }

    @PostMapping("/api/v1/queries/validate")
    public Object validate(@RequestHeader(value = "Authorization", required = false) String auth, @RequestBody QueryCompiler.QueryRequest body) {
        return success(service.validate(bearer(auth), body));
    }

    @PostMapping("/api/v1/queries/execute")
    public Object execute(@RequestHeader(value = "Authorization", required = false) String auth, @RequestBody QueryCompiler.QueryRequest body) {
        return success(service.execute(bearer(auth), body));
    }

    static Map<String, Object> success(Object data) {
        var response = new LinkedHashMap<String, Object>();
        response.put("rscode", "0"); response.put("result", null); response.put("data", data); return response;
    }

    static String bearer(String auth) {
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() > 4103 || auth.length() <= 7
                || !auth.substring(7).matches("[!-~]+")) {
            throw new QueryException("AUTH_REQUIRED", 401, "需要 AIO Life 登录 Token 或 API Key");
        }
        return auth.substring(7);
    }
}
