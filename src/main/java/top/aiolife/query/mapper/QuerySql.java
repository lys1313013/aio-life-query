package top.aiolife.query.mapper;

import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import top.aiolife.query.QueryCompiler.Plan;
import top.aiolife.query.QueryDatasets;
import top.aiolife.query.QueryDatasets.Dataset;
import top.aiolife.query.QueryDatasets.Field;
import top.aiolife.query.QueryDatasets.Relation;
import top.aiolife.query.QueryException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;

/** 只接收编译后的计划。表列来自发布清单，所有外部值（含 GraphQL 别名）均为绑定参数。 */
public final class QuerySql {
    private static final Map<String, String> SOURCES = loadSources();
    private final String userId;
    private final List<Object> values = new ArrayList<>();
    private final String sql;

    public QuerySql(Plan plan, String userId) {
        if (userId == null || !userId.matches("[0-9]{1,19}")) throw QueryException.denied();
        this.userId = userId;
        Dataset dataset = QueryDatasets.named(plan.dataset());
        boolean detail = dataset.root().equals(plan.root());
        if (!detail && !dataset.statsRoot().equals(plan.root())) throw QueryException.invalid();

        JsonNode where = plan.variables().get("where");
        String source = dataset.nativeSql() == null ? "public." + identifier(dataset.name()) : SOURCES.get(dataset.nativeSql());
        var from = new StringBuilder(" FROM ").append(source).append(" r");
        var joins = new LinkedHashMap<String, String>();
        dataset.relations().forEach((name, relation) -> {
            if (where.has(name) || plan.selectedFields().containsValue(name)) {
                String alias = "rel" + joins.size();
                joins.put(name, alias);
                from.append(" LEFT JOIN LATERAL ").append(SOURCES.get(relation.nativeSql()))
                        .append(' ').append(alias).append(" ON true");
            }
        });

        String projection = object(plan.selectedFields(), entry -> {
            String name = entry.getValue();
            var nested = plan.relationSelections().get(entry.getKey());
            if (!detail) return aggregate(dataset, name, nested);
            Relation relation = dataset.relations().get(name);
            if (relation == null) return output("r", dataset.fields().get(name));
            String alias = joins.get(name);
            String fields = object(nested, field -> output(alias, relation.fields().get(field.getValue())));
            return "CASE WHEN " + alias + ".id IS NOT NULL THEN " + fields + " END";
        });

        // 明细和聚合共用强制条件。客户端的 userId、isDeleted 只能进一步缩小范围。
        var query = new StringBuilder("SELECT ").append(projection).append("::text").append(from)
                .append(" WHERE r.user_id = CAST(#{userId} AS bigint) AND r.is_deleted = 0");
        where.properties().forEach(entry -> {
            String name = entry.getKey();
            Relation relation = dataset.relations().get(name);
            if (relation == null) {
                filter(query, "r", dataset.fields().get(name), entry.getValue());
            } else {
                entry.getValue().properties().forEach(item ->
                        filter(query, joins.get(name), relation.fields().get(item.getKey()), item.getValue()));
            }
        });
        if (detail) {
            var order = new StringJoiner(", ");
            for (var item : plan.variables().get("orderBy")) {
                var field = item.properties().iterator().next();
                if (!dataset.orderFields().contains(field.getKey())) throw QueryException.invalid();
                String direction = switch (field.getValue().stringValue()) {
                    case "Asc" -> " ASC NULLS LAST";
                    case "Desc" -> " DESC NULLS FIRST";
                    default -> throw QueryException.invalid();
                };
                order.add(column("r", dataset.fields().get(field.getKey())) + direction);
            }
            query.append(" ORDER BY ").append(order).append(" LIMIT ").append(bind(plan.limit()))
                    .append(" OFFSET ").append(bind(plan.variables().get("offset").intValue()));
        }
        sql = query.toString();
    }

    public static String statement(QuerySql request) { return request.sql; }
    public String getUserId() { return userId; }
    public List<Object> getValues() { return Collections.unmodifiableList(values); }

    private String bind(Object value) {
        values.add(value);
        return "#{values[" + (values.size() - 1) + "]}";
    }

    private String object(Map<String, String> fields, Function<Map.Entry<String, String>, String> expression) {
        var args = new StringJoiner(", ", "json_object(", ")");
        for (var field : fields.entrySet()) {
            args.add("CAST(" + bind(field.getKey()) + " AS text) VALUE " + expression.apply(field));
        }
        return args.toString();
    }

    private String aggregate(Dataset dataset, String name, Map<String, String> functions) {
        if ("count".equals(name)) return "count(*)::text";
        String column = column("r", dataset.fields().get(name));
        return object(functions, entry -> {
            if ("countDistinct".equals(entry.getValue()) && dataset.distinctFields() != null
                    && dataset.distinctFields().contains(name)) return "count(DISTINCT " + column + ")::text";
            if (!dataset.aggregateFields().contains(name)) throw QueryException.invalid();
            return switch (entry.getValue()) {
                case "sum" -> "sum(" + column + ")::text";
                case "min" -> "min(" + column + ")::text";
                case "max" -> "max(" + column + ")::text";
                default -> throw QueryException.invalid();
            };
        });
    }

    private void filter(StringBuilder query, String alias, Field field, JsonNode condition) {
        String column = column(alias, field);
        condition.properties().forEach(entry -> {
            String operator = switch (entry.getKey()) {
                case "_eq" -> " = ";
                case "_gte" -> " >= ";
                case "_lt" -> " < ";
                case "_lte" -> " <= ";
                default -> throw QueryException.invalid();
            };
            JsonNode value = entry.getValue();
            String parameter = bind(value.isIntegralNumber() ? value.intValue() : value.stringValue());
            String expression = switch (field.sqlType()) {
                case "BIGINT" -> "CAST(" + parameter + " AS bigint)";
                case "DATE" -> "CAST(" + parameter + " AS date)";
                case "TIMESTAMP" -> "CAST(" + parameter + " AS timestamp)";
                case "NUMERIC" -> "CAST(" + parameter + " AS numeric)";
                case "INTEGER", "SMALLINT", "TEXT", "VARCHAR" -> parameter;
                default -> throw QueryException.invalid();
            };
            query.append(" AND ").append(column).append(operator).append(expression);
        });
    }

    private static String output(String alias, Field field) {
        String column = column(alias, field);
        return switch (field.kind()) {
            case "ID", "DECIMAL" -> column + "::text";
            default -> column;
        };
    }

    private static String column(String alias, Field field) {
        if (field == null) throw QueryException.invalid();
        return alias + "." + identifier(field.column());
    }

    private static String identifier(String name) {
        if (!name.matches("[a-z][a-z0-9_]*")) throw new IllegalStateException("无效的发布字段");
        return '"' + name + '"';
    }

    private static Map<String, String> loadSources() {
        var sources = new HashMap<String, String>();
        for (Dataset dataset : QueryDatasets.all()) {
            if (dataset.nativeSql() != null) sources.computeIfAbsent(dataset.nativeSql(), QuerySql::load);
            dataset.relations().values().forEach(r -> sources.computeIfAbsent(r.nativeSql(), QuerySql::load));
        }
        return Map.copyOf(sources);
    }

    private static String load(String path) {
        if (!path.matches("sql/[a-z-]+[.]sql")) throw new IllegalStateException("无效的查询资源");
        try {
            return "(\n" + new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8) + "\n)";
        } catch (IOException error) {
            throw new IllegalStateException("缺少已发布的查询资源", error);
        }
    }
}
