package top.aiolife.query;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import top.aiolife.query.mapper.QuerySql;

import static org.junit.jupiter.api.Assertions.*;

class QuerySqlTest {
    private final JsonMapper json = new JsonMapper();
    private final QueryCompiler compiler = new QueryCompiler(json);

    QuerySqlTest() throws Exception {}

    @Test void aliasesValuesAndIdentityStayInBindingsAndFiltersCannotReplaceOwnership() {
        String title = "Alice's 100% 阅读";
        var request = new QueryCompiler.QueryRequest("""
                query Q($title: String!) {
                  records: timeRecords(where: {
                    date: {_gte:"2026-09-01", _lt:"2026-10-01"}, title: {_eq:$title},
                    userId: {_eq:"102"}, isDeleted: {_eq:1}
                  }, orderBy:[{startMinute:Desc}], limit:17, offset:8) {
                    publicAlias:id kind:category { nestedAlias:name }
                  }
                }
                """, json.createObjectNode().put("title", title), null);
        var plan = compiler.compile(compiler.resolve(request));
        var statement = new QuerySql(plan, "9007199254740993");
        String sql = QuerySql.statement(statement);
        assertTrue(sql.contains("r.user_id = CAST(#{userId} AS bigint) AND r.is_deleted = 0"));
        assertTrue(sql.contains("r.\"user_id\" = CAST(#{values["));
        assertTrue(sql.contains("r.\"is_deleted\" = #{values["));
        assertTrue(sql.contains("r.\"start_minute\" DESC NULLS FIRST, r.\"id\" ASC NULLS LAST"));
        assertTrue(sql.contains("LEFT JOIN LATERAL"));
        assertFalse(sql.contains("9007199254740993"));
        for (var value : new Object[]{title, "publicAlias", "nestedAlias", "102", "2026-10-01", 17, 8}) {
            assertTrue(statement.getValues().contains(value));
            assertFalse(sql.contains(value instanceof Integer ? " " + value + " " : value.toString()));
        }
        assertThrows(QueryException.class, () -> new QuerySql(plan, null));
    }

    @Test void statisticsDoNotReadDetailRowsOrUnusedRelations() {
        var request = new QueryCompiler.QueryRequest("""
                { timeRecordStats(where:{date:{_gte:"2026-09-01",_lt:"2026-10-01"}}) {
                   count date { countDistinct } durationMinutes { sum max min }
                } }
                """, null, null);
        String sql = QuerySql.statement(new QuerySql(compiler.compile(compiler.resolve(request)), "101"));
        assertTrue(sql.contains("count(DISTINCT r.\"date\")"));
        assertTrue(sql.contains("sum(r.\"duration_minutes\")"));
        assertFalse(sql.contains("JOIN"));
        assertFalse(sql.contains("ORDER BY"));
        assertFalse(sql.contains("LIMIT"));
    }

    @Test void jsonOutputCannotBeUsedAsAVariableFilter() {
        var variables = json.createObjectNode();
        var where = variables.putObject("where");
        where.putObject("createdAt").put("_gte", "2026-09-01").put("_lt", "2026-10-01");
        where.putObject("pagesInfo").put("_eq", "{}");
        var request = compiler.resolve(new QueryCompiler.QueryRequest(
                "query Q($where:BVideoBoolExp!){bVideos(where:$where){id}}", variables, null));
        assertThrows(QueryException.class, () -> compiler.compile(request));
    }
}
