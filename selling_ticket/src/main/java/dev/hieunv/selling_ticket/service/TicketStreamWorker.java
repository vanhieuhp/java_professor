package dev.hieunv.selling_ticket.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class TicketStreamWorker {

    private static final String CONSUMER_NAME = "worker-1";
    private static final int BATCH_SIZE = 200;

    private final StringRedisTemplate redisTemplate;
    private final TicketRedisService ticketRedisService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    @PostConstruct
    public void init() {
        ticketRedisService.ensureConsumerGroup();
        log.info("TicketStreamWorker started (stream={}, group={}, consumer={}, batchSize={})",
                TicketRedisService.ORDER_STREAM_KEY,
                TicketRedisService.ORDER_GROUP_NAME,
                CONSUMER_NAME,
                BATCH_SIZE);
    }

    @Scheduled(fixedDelay = 50)
    public void consumeBatch() {
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                Consumer.from(TicketRedisService.ORDER_GROUP_NAME, CONSUMER_NAME),
                StreamReadOptions.empty().count(BATCH_SIZE),
                StreamOffset.create(TicketRedisService.ORDER_STREAM_KEY, ReadOffset.lastConsumed())
        );

        if (records == null || records.isEmpty()) {
            return;
        }

        long startMs = System.currentTimeMillis();
        try {
            Map<String, Integer> soldByEvent = persistBatch(records);

            // Acknowledge records only after Postgres commits the batch.
            RecordId[] ids = records.stream().map(MapRecord::getId).toArray(RecordId[]::new);
            redisTemplate.opsForStream().acknowledge(
                    TicketRedisService.ORDER_STREAM_KEY,
                    TicketRedisService.ORDER_GROUP_NAME,
                    ids
            );
            redisTemplate.opsForStream().delete(TicketRedisService.ORDER_STREAM_KEY, ids);

            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("Processed batch: records={}, soldByEvent={}, elapsed={}ms",
                    records.size(), soldByEvent, elapsedMs);
        } catch (Exception ex) {
            log.error("Batch insert failed for {} orders", records.size(), ex);
        }
    }

    public Map<String, Integer> persistBatch(List<MapRecord<String, Object, Object>> records) {
        Map<String, Integer> soldByEvent = new HashMap<>();
        int size = records.size();
        String[] orderCodes = new String[size];
        String[] eventIds = new String[size];
        String[] userIds = new String[size];
        Integer[] quantities = new Integer[size];

        for (int i = 0; i < size; i++) {
            Map<Object, Object> body = records.get(i).getValue();
            orderCodes[i] = body.get("orderCode").toString();
            eventIds[i] = body.get("eventId").toString();
            userIds[i] = body.get("userId").toString();
            quantities[i] = Integer.parseInt(body.get("quantity").toString());
        }

        Timestamp now = Timestamp.from(Instant.now());

        // Use unnest with RETURNING instead of batchUpdate counts.
        // pgjdbc returns SUCCESS_NO_INFO (-2) for rewritten multi-value inserts.
        String sql = """
                WITH inserted AS (
                    INSERT INTO ticket_orders (order_code, event_id, user_id, quantity, created_at)
                    SELECT u.order_code, u.event_id, u.user_id, u.quantity, ?
                    FROM unnest(?, ?, ?, ?) AS u(order_code, event_id, user_id, quantity)
                    ON CONFLICT (order_code) DO NOTHING
                    RETURNING event_id, quantity
                ),
                agg AS (
                    SELECT event_id, SUM(quantity)::int AS total_qty
                    FROM inserted
                    GROUP BY event_id
                ),
                updated AS (
                    UPDATE ticket_events e
                    SET remaining_stock = e.remaining_stock - a.total_qty
                    FROM agg a
                    WHERE e.id = a.event_id
                    RETURNING a.event_id, a.total_qty
                )
                SELECT event_id, total_qty FROM updated
                """;

        transactionTemplate.executeWithoutResult(status ->
                jdbcTemplate.query(con -> {
                    PreparedStatement ps = con.prepareStatement(sql);
                    ps.setTimestamp(1, now);
                    ps.setArray(2, con.createArrayOf("varchar", orderCodes));
                    ps.setArray(3, con.createArrayOf("varchar", eventIds));
                    ps.setArray(4, con.createArrayOf("varchar", userIds));
                    ps.setArray(5, con.createArrayOf("int4", quantities));
                    return ps;
                }, rs -> {
                    soldByEvent.put(rs.getString("event_id"), rs.getInt("total_qty"));
                })
        );
        return soldByEvent;
    }
}
