package top.aiolife.query;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AIO_QUERY_TEST_REDIS_PORT", matches = "[0-9]+")
class ExecutionStoreIntegrationTest {
    private LettuceConnectionFactory connection;
    private ExecutionStore store;
    private final String userId = UUID.randomUUID().toString();

    @BeforeEach void setup() {
        connection = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(System.getenv("AIO_QUERY_TEST_REDIS_PORT"))));
        connection.afterPropertiesSet(); connection.start();
        store = new ExecutionStore(new StringRedisTemplate(connection));
    }
    @AfterEach void close() { connection.destroy(); }

    @Test void leasesEnforceUserAndGlobalConcurrencyAndRelease() {
        try (var first = store.acquire(userId); var second = store.acquire(userId)) {
            assertThrows(QueryException.class, () -> store.acquire(userId));
        }
        var leases = new ArrayList<ExecutionStore.Lease>();
        try {
            for (int i = 0; i < 10; i++) leases.add(store.acquire(userId + i));
            assertThrows(QueryException.class, () -> store.acquire(userId));
        } finally { leases.forEach(ExecutionStore.Lease::close); }
        try (var available = store.acquire(userId)) { assertNotNull(available); }
    }

    @Test void rateQuotaIsPerUserAndExpires() {
        for (int i = 0; i < 30; i++) store.rate(userId);
        assertEquals("QUERY_LIMIT_EXCEEDED", assertThrows(QueryException.class, () -> store.rate(userId)).code());
        assertDoesNotThrow(() -> store.rate(userId + "-other"));
        var redis = new StringRedisTemplate(connection);
        assertTrue(redis.getExpire("aioQuery:rate:v1:" + userId) > 0);
    }
}
