package com.tongji.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import com.tongji.counter.schema.UserCounterKeys;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Aggregates counter events and periodically folds them into SDS counters.
 */
@Service
public class CounterAggregationConsumer {

    private static final String USER_AGG_PREFIX = "uagg:" + CounterSchema.SCHEMA_ID + ":";

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> entityIncrScript;
    private final DefaultRedisScript<Long> userIncrScript;
    private final DefaultRedisScript<Long> decrScript;
    private final DefaultRedisScript<Long> aggregateScript;
    private final KnowPostMapper knowPostMapper;
    private final Cache<Long, Long> authorCache;

    public CounterAggregationConsumer(ObjectMapper objectMapper, StringRedisTemplate redis, KnowPostMapper knowPostMapper) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.knowPostMapper = knowPostMapper;
        this.authorCache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfterWrite(Duration.ofMinutes(30))
                .build();

        this.entityIncrScript = new DefaultRedisScript<>();
        this.entityIncrScript.setResultType(Long.class);
        this.entityIncrScript.setScriptText(INCR_ENTITY_FIELD_LUA);

        this.userIncrScript = new DefaultRedisScript<>();
        this.userIncrScript.setResultType(Long.class);
        this.userIncrScript.setScriptText(INCR_USER_FIELD_LUA);

        this.decrScript = new DefaultRedisScript<>();
        this.decrScript.setResultType(Long.class);
        this.decrScript.setScriptText(DECR_FIELD_LUA);

        this.aggregateScript = new DefaultRedisScript<>();
        this.aggregateScript.setResultType(Long.class);
        this.aggregateScript.setScriptText(AGGREGATE_LUA);
    }

    @KafkaListener(topics = CounterTopics.EVENTS, groupId = "counter-agg")
    public void onMessage(String message, Acknowledgment ack) throws Exception {
        CounterEvent evt = objectMapper.readValue(message, CounterEvent.class);
        try {
            Long authorId = resolveAuthorId(evt);
            String entityAggKey = CounterKeys.aggKey(evt.getEntityType(), evt.getEntityId());
            if (authorId == null) {
                redis.execute(aggregateScript, List.of(entityAggKey),
                        String.valueOf(evt.getIdx()),
                        String.valueOf(evt.getDelta()));
            } else {
                redis.execute(aggregateScript, List.of(entityAggKey, userAggKey(authorId)),
                        String.valueOf(evt.getIdx()),
                        String.valueOf(evt.getDelta()),
                        authorField(evt));
            }
            ack.acknowledge();
        } catch (Exception ex) {
            // Do not ack. Kafka will retry this event.
        }
    }

    private Long resolveAuthorId(CounterEvent evt) {
        if (!"knowpost".equals(evt.getEntityType()) || authorField(evt) == null) {
            return null;
        }
        if (evt.getEntityId() == null || evt.getEntityId().isBlank()) {
            return null;
        }
        Long postId;
        try {
            postId = Long.parseLong(evt.getEntityId());
        } catch (NumberFormatException ex) {
            return null;
        }
        Long cached = authorCache.getIfPresent(postId);
        if (cached != null) {
            return cached;
        }
        KnowPost post = knowPostMapper.findById(postId);
        if (post == null || post.getCreatorId() == null || post.getCreatorId() <= 0) {
            return null;
        }
        authorCache.put(postId, post.getCreatorId());
        return post.getCreatorId();
    }

    private String authorField(CounterEvent evt) {
        return switch (evt.getMetric()) {
            case "like" -> "4";
            case "fav" -> "5";
            default -> null;
        };
    }

    @Scheduled(fixedDelay = 1000L)
    public void flush() {
        flushEntityCounters();
        flushUserCounters();
    }

    private void flushEntityCounters() {
        Set<String> keys = redis.keys("agg:" + CounterSchema.SCHEMA_ID + ":*");
        if (keys == null || keys.isEmpty()) {
            return;
        }

        for (String aggKey : keys) {
            Map<Object, Object> entries = redis.opsForHash().entries(aggKey);
            if (entries.isEmpty()) {
                continue;
            }

            String[] parts = aggKey.split(":", 4);
            if (parts.length < 4) {
                continue;
            }

            String cntKey = CounterKeys.sdsKey(parts[2], parts[3]);
            foldHashIntoSds(aggKey, cntKey, entries, entityIncrScript);
        }
    }

    private void flushUserCounters() {
        Set<String> keys = redis.keys(USER_AGG_PREFIX + "*");
        if (keys == null || keys.isEmpty()) {
            return;
        }

        for (String aggKey : keys) {
            Map<Object, Object> entries = redis.opsForHash().entries(aggKey);
            if (entries.isEmpty()) {
                continue;
            }

            String authorId = aggKey.substring(USER_AGG_PREFIX.length());
            String cntKey = UserCounterKeys.sdsKey(Long.parseLong(authorId));
            foldHashIntoSds(aggKey, cntKey, entries, userIncrScript);
        }
    }

    private void foldHashIntoSds(
            String aggKey,
            String cntKey,
            Map<Object, Object> entries,
            DefaultRedisScript<Long> incrScript
    ) {
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String field = String.valueOf(entry.getKey());
            long delta;
            int idx;
            try {
                delta = Long.parseLong(String.valueOf(entry.getValue()));
                idx = Integer.parseInt(field);
            } catch (NumberFormatException ex) {
                continue;
            }
            if (delta == 0) {
                continue;
            }

            try {
                redis.execute(incrScript, List.of(cntKey),
                        String.valueOf(CounterSchema.SCHEMA_LEN),
                        String.valueOf(CounterSchema.FIELD_SIZE),
                        String.valueOf(idx),
                        String.valueOf(delta));
                redis.execute(decrScript, List.of(aggKey), field, String.valueOf(delta));
            } catch (Exception ex) {
                // Leave the hash field for the next scheduled flush.
            }
        }

        Long size = redis.opsForHash().size(aggKey);
        if (size != null && size == 0L) {
            redis.delete(aggKey);
        }
    }

    private static String userAggKey(long authorId) {
        return USER_AGG_PREFIX + authorId;
    }

    private static final String AGGREGATE_LUA = """
            local entityAggKey = KEYS[1]
            local entityField = ARGV[1]
            local delta = tonumber(ARGV[2])
            redis.call('HINCRBY', entityAggKey, entityField, delta)
            if #KEYS > 1 and ARGV[3] and ARGV[3] ~= '' then
                redis.call('HINCRBY', KEYS[2], ARGV[3], delta)
            end
            return 1
            """;

    private static final String INCR_ENTITY_FIELD_LUA = """
            local cntKey = KEYS[1]
            local schemaLen = tonumber(ARGV[1])
            local fieldSize = tonumber(ARGV[2])
            local idx = tonumber(ARGV[3])
            local delta = tonumber(ARGV[4])

            local function read32be(s, off)
              local b = {string.byte(s, off+1, off+4)}
              local n = 0
              for i=1,4 do n = n * 256 + b[i] end
              return n
            end

            local function write32be(n)
              local t = {}
              for i=4,1,-1 do t[i] = n % 256; n = math.floor(n/256) end
              return string.char(unpack(t))
            end

            local cnt = redis.call('GET', cntKey)
            if not cnt then cnt = string.rep(string.char(0), schemaLen * fieldSize) end
            local off = idx * fieldSize
            local v = read32be(cnt, off) + delta
            if v < 0 then v = 0 end
            local seg = write32be(v)
            cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
            redis.call('SET', cntKey, cnt)
            return 1
            """;

    private static final String INCR_USER_FIELD_LUA = """
            local cntKey = KEYS[1]
            local schemaLen = tonumber(ARGV[1])
            local fieldSize = tonumber(ARGV[2])
            local idx = tonumber(ARGV[3])
            local delta = tonumber(ARGV[4])

            local function read32be(s, off)
              local b = {string.byte(s, off+1, off+4)}
              local n = 0
              for i=1,4 do n = n * 256 + b[i] end
              return n
            end

            local function write32be(n)
              local t = {}
              for i=4,1,-1 do t[i] = n % 256; n = math.floor(n/256) end
              return string.char(unpack(t))
            end

            local cnt = redis.call('GET', cntKey)
            if not cnt then cnt = string.rep(string.char(0), schemaLen * fieldSize) end
            local off = (idx - 1) * fieldSize
            local v = read32be(cnt, off) + delta
            if v < 0 then v = 0 end
            local seg = write32be(v)
            cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
            redis.call('SET', cntKey, cnt)
            return 1
            """;

    private static final String DECR_FIELD_LUA = """
            local key = KEYS[1]
            local field = ARGV[1]
            local delta = tonumber(ARGV[2])
            local v = redis.call('HINCRBY', key, field, -delta)
            if v == 0 then
                redis.call('HDEL', key, field)
            end
            return v
            """;
}
