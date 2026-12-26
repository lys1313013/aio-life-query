package top.aiolife.query;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.aiolife.query.mapper.QueryMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
class QueryDatabase {
    @Bean(destroyMethod = "close")
    HikariDataSource queryDataSource(@Value("${aio.query.database-url}") String url) {
        var pool = new HikariConfig();
        pool.setDataSource(postgres(url));
        pool.setPoolName("query-read");
        pool.setReadOnly(true);
        pool.setAutoCommit(false);
        pool.setMaximumPoolSize(10);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(3000);
        pool.setValidationTimeout(1500);
        return new HikariDataSource(pool);
    }

    // 沿用标准 PostgreSQL URI。用户名和密码单独交给驱动，不拼接进 JDBC URL 或异常。
    static PGSimpleDataSource postgres(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getRawUserInfo() == null) throw new IllegalArgumentException();
            String[] credentials = uri.getRawUserInfo().split(":", 2);
            if (!"postgresql".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getFragment() != null
                    || !uri.getRawPath().matches("/[^/]+") || credentials.length != 2
                    || credentials[0].isEmpty() || credentials[1].isEmpty()) throw new IllegalArgumentException();
            var source = new PGSimpleDataSource();
            source.setServerNames(new String[]{uri.getHost()});
            if (uri.getPort() > 0) source.setPortNumbers(new int[]{uri.getPort()});
            source.setDatabaseName(decode(uri.getRawPath().substring(1)));
            source.setUser(decode(credentials[0]));
            source.setPassword(decode(credentials[1]));
            if (uri.getRawQuery() != null) {
                var seen = new HashSet<String>();
                for (String item : uri.getRawQuery().split("&")) {
                    String[] pair = item.split("=", 2);
                    if (pair.length != 2 || pair[1].isEmpty() || !seen.add(pair[0])) throw new IllegalArgumentException();
                    String value = decode(pair[1]);
                    switch (pair[0]) {
                        case "sslmode" -> {
                            if (!Set.of("disable", "allow", "prefer", "require", "verify-ca", "verify-full").contains(value))
                                throw new IllegalArgumentException();
                            source.setSslMode(value);
                        }
                        case "sslrootcert" -> source.setSslRootCert(value);
                        case "sslcert" -> source.setSslCert(value);
                        case "sslkey" -> source.setSslKey(value);
                        default -> throw new IllegalArgumentException();
                    }
                }
            }
            // 本地 SSH 使用私有 Unix 套接字，不在开发机开放数据库转发端口。
            String socket = System.getProperty("aio.query.localSocket");
            if (socket != null) {
                source.setSocketFactory("org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg");
                source.setSocketFactoryArg(socket);
            }
            source.setApplicationName("aio-life-query");
            source.setReadOnly(true);
            source.setConnectTimeout(2);
            source.setSocketTimeout(7);
            source.setCancelSignalTimeout(2);
            source.setMaxResultBuffer(Integer.toString(QueryExecutor.MAX_BYTES * 2));
            return source;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("AIO_QUERY_DATABASE_URL 必须是含只读账号的 PostgreSQL URI，请检查编码及 TLS 参数");
        }
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    @Bean
    SqlSessionFactory querySessions(HikariDataSource pool) {
        var config = new org.apache.ibatis.session.Configuration(
                new Environment("query-read", new JdbcTransactionFactory(), pool));
        // 避免 MyBatis 在调试级别记录查询变量和结果行。
        config.setLogImpl(NoLoggingImpl.class);
        config.setCacheEnabled(false);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.addMapper(QueryMapper.class);
        var sessions = new SqlSessionFactoryBuilder().build(config);
        if (!ready(sessions)) {
            throw new IllegalStateException("请检查 PostgreSQL 18+、非超级用户只读账号和 1ms 至 5s 的 statement_timeout");
        }
        return sessions;
    }

    @Bean
    HealthIndicator queryDatabaseHealth(SqlSessionFactory sessions) {
        return () -> ready(sessions) ? Health.up().build() : Health.down().build();
    }

    private boolean ready(SqlSessionFactory sessions) {
        try (var session = sessions.openSession()) {
            return session.getMapper(QueryMapper.class).ready();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
