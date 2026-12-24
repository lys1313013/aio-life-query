package top.aiolife.query.mapper;

import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;

import java.util.List;

public interface QueryMapper {
    @SelectProvider(type = QuerySql.class, method = "statement")
    @Options(timeout = 5, useCache = false)
    List<String> select(QuerySql request);

    @Select("""
            SELECT current_setting('server_version_num')::int >= 180000
               AND current_setting('default_transaction_read_only') = 'on'
               AND current_setting('transaction_read_only') = 'on'
               AND current_setting('is_superuser') = 'off'
               AND current_setting('statement_timeout')::interval > interval '0'
               AND current_setting('statement_timeout')::interval <= interval '5 seconds'
            """)
    @Options(timeout = 2, useCache = false)
    boolean ready();
}
