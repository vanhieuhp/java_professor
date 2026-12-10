package dev.hieunv.selling_ticket.service;

import dev.hieunv.selling_ticket.dto.StreamHealthResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class TicketRedisService {

    private static final String STOCK_KEY_PREFIX = "ticket:stock:";
    public static final String ORDER_STREAM_KEY = "ticket:orders:stream";
    public static final String ORDER_GROUP_NAME = "ticket-order-group";
    public static final String ORDER_DLQ_KEY = "ticket:orders:dlq";

    private static final String RESERVE_AND_ENQUEUE_LUA = """
            local stock = tonumber(redis.call('GET', KEYS[1]) or '-1')
            local qty = tonumber(ARGV[1])
            if stock < qty then
                return -1
            end
            local remaining = redis.call('DECRBY', KEYS[1], qty)
            redis.call('XADD', KEYS[2], '*',
            'orderCode', ARGV[2],
            'eventId', ARGV[3],
            'userId', ARGV[4],
            'quantity', ARGV[1]
            )
            return remaining
            """;

    // Check and decrement stock in one Redis step to prevent overselling.
    private static final String RESERVE_LUA = """
            local stock = tonumber(redis.call('GET', KEYS[1]) or '-1')
            local qty = tonumber(ARGV[1])
            if stock < qty then
                return -1
            end
            return redis.call('DECRBY', KEYS[1], qty)
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> reserveScript;
    private final DefaultRedisScript<Long> reserveAndEnqueueScript;

    public void ensureConsumerGroup() {
        try {
            redisTemplate.opsForStream().createGroup(ORDER_STREAM_KEY, ReadOffset.from("0-0"), ORDER_GROUP_NAME);
            log.info("Created Redis stream consumer group: stream={}, group={}", ORDER_STREAM_KEY, ORDER_GROUP_NAME);
        } catch (Exception e) {
            log.debug("Redis consumer group init skipped (likely exists): {}", e.getMessage());
        }
    }

    public long reserveAndEnqueue(String orderCode, String eventId, String userId, int quantity) {
        Long remaining = redisTemplate.execute(
                reserveAndEnqueueScript,
                List.of(stockKey(eventId), ORDER_STREAM_KEY),
                String.valueOf(quantity),
                orderCode,
                eventId,
                userId
        );
        return remaining != null ? remaining : -1L;
    }

    public TicketRedisService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.reserveScript = new DefaultRedisScript<>();
        this.reserveScript.setScriptText(RESERVE_LUA);
        this.reserveScript.setResultType(Long.class);
        this.reserveAndEnqueueScript = new DefaultRedisScript<>();
        this.reserveAndEnqueueScript.setScriptText(RESERVE_AND_ENQUEUE_LUA);
        this.reserveAndEnqueueScript.setResultType(Long.class);
    }

    public void initStock(String eventId, int stock) {
        redisTemplate.opsForValue().set(stockKey(eventId), String.valueOf(stock));
        ensureConsumerGroup();
        log.info("Redis stock initialized: key={} stock={}", stockKey(eventId), stock);
    }

    public long getRemainingStock(String eventId) {
        String value = redisTemplate.opsForValue().get(stockKey(eventId));
        return value != null ? Long.parseLong(value) : -1L;
    }

    public StreamHealthResponse getStreamHealth() {
        Long streamLength = redisTemplate.opsForStream().size(ORDER_STREAM_KEY);
        Long dlqLength = redisTemplate.opsForStream().size(ORDER_DLQ_KEY);
        PendingMessagesSummary pending = redisTemplate.opsForStream().pending(ORDER_STREAM_KEY, ORDER_GROUP_NAME);
        return new StreamHealthResponse(
                streamLength != null ? streamLength : 0L,
                pending != null ? pending.getTotalPendingMessages() : 0L,
                pending != null ? pending.getPendingMessagesPerConsumer() : Map.of(),
                dlqLength != null ? dlqLength : 0L
        );
    }

    private String stockKey(String eventId) {
        return STOCK_KEY_PREFIX + eventId;
    }
}
