package top.aiolife.query;

import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import top.aiolife.query.mapper.QueryMapper;
import top.aiolife.query.mapper.QuerySql;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Component
public class QueryExecutor {
    static final int MAX_BYTES = 1_000_000;
    private final SqlSessionFactory sessions;
    private final JsonMapper json;

    public QueryExecutor(SqlSessionFactory sessions, JsonMapper json) {
        this.sessions = sessions;
        this.json = json;
    }

    public ObjectNode execute(QueryCompiler.Plan plan, String userId) {
        var statement = new QuerySql(plan, userId);
        List<String> rows;
        try (var session = sessions.openSession()) {
            rows = session.getMapper(QueryMapper.class).select(statement);
        } catch (RuntimeException failure) {
            // MyBatis 异常可包含 SQL 和参数，不能进入对外错误或审计。
            throw new QueryException("UPSTREAM_QUERY_FAILED", 502, "查询执行失败，未返回部分结果");
        }
        var data = json.createObjectNode();
        boolean detail = QueryDatasets.named(plan.dataset()).root().equals(plan.root());
        if (rows.size() > plan.limit() || (!detail && rows.size() != 1)) {
            throw new QueryException("UPSTREAM_QUERY_FAILED", 502, "查询结果行数异常");
        }
        var items = json.createArrayNode();
        int bytes = plan.responseKey().length() + 5 + (detail ? 2 : 0);
        for (String row : rows) {
            bytes += row.getBytes(StandardCharsets.UTF_8).length + (items.isEmpty() ? 0 : 1);
            if (bytes > MAX_BYTES) throw new QueryException("UPSTREAM_UNAVAILABLE", 503, "查询响应超限");
            items.add(json.readTree(row));
        }
        return data.set(plan.responseKey(), detail ? items : items.get(0));
    }
}
