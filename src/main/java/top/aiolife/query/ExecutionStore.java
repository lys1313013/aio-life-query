package top.aiolife.query;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
public class ExecutionStore {
    private final StringRedisTemplate redis;
    private static final DefaultRedisScript<Long> RATE = new DefaultRedisScript<>(
            "local n=redis.call('incr',KEYS[1]); if n==1 then redis.call('expire',KEYS[1],60) end; return n", Long.class);
    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            for _,k in ipairs(KEYS) do redis.call('zremrangebyscore',k,'-inf',ARGV[1]) end
            if redis.call('zcard',KEYS[1])>=2 or redis.call('zcard',KEYS[2])>=10 then return 0 end
            for _,k in ipairs(KEYS) do redis.call('zadd',k,ARGV[2],ARGV[3]); redis.call('expire',k,60) end
            return 1
            """, Long.class);

    public ExecutionStore(StringRedisTemplate redis) { this.redis = redis; }

    public void rate(String userId) {
        Long count = redis.execute(RATE, List.of("aioQuery:rate:v1:" + userId));
        if (count == null || count > 30) throw new QueryException("QUERY_LIMIT_EXCEEDED", 429, "查询过于频繁");
    }

    public Lease acquire(String userId) {
        String id = UUID.randomUUID().toString();
        List<String> keys = List.of("aioQuery:running:v1:" + userId, "aioQuery:running:v1:global");
        long now = System.currentTimeMillis();
        if (!Long.valueOf(1).equals(redis.execute(ACQUIRE, keys, Long.toString(now), Long.toString(now + 30000), id))) {
            throw new QueryException("QUERY_LIMIT_EXCEEDED", 429, "查询并发已达上限");
        }
        return new Lease(keys, id);
    }

    public final class Lease implements AutoCloseable {
        private final List<String> keys;
        private final String id;
        private Lease(List<String> keys, String id) { this.keys = keys; this.id = id; }
        public void close() { for (String key : keys) redis.opsForZSet().remove(key, id); }
    }
}
