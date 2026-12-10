package dev.hieunv.selling_ticket.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@RequiredArgsConstructor
@Slf4j
public class TicketStreamWorker implements SmartLifecycle {

    private static final String CONSUMER_NAME = "worker-1";
    private static final int BATCH_SIZE = 200;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 15;
    private static final Duration BLOCK_TIMEOUT = Duration.ofMillis(200);
    private static final long ERROR_BACKOFF_MS = 500;
    private static final int MAX_FIELD_LENGTH = 64;


    private final StringRedisTemplate redisTemplate;
    private final TicketRedisService ticketRedisService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService workerExecutor;

    @Value("${ticket.worker.concurrency:4}")
    private int concurrency;

    @Value("${ticket.worker.claim-min-idle-ms:5000}")
    private long claimMinIdleMs;

    @Value("${ticket.worker.max-deliveries:3}")
    private int maxDeliveries;

    @Scheduled(fixedDelay = 2000)
    public void recoverPendingMessages() {
        if (!running.get()) {
            return;
        }
        String consumerName = "reclaimer-" + instanceId;
        try {
            PendingMessages pending = redisTemplate.opsForStream().pending(
                    TicketRedisService.ORDER_STREAM_KEY,
                    TicketRedisService.ORDER_GROUP_NAME,
                    Range.unbounded(), BATCH_SIZE, Duration.ofMillis(claimMinIdleMs));

            List<RecordId> toReclaim = new ArrayList<>();
            List<RecordId> toDeadLetter = new ArrayList<>();
            for (PendingMessage pm : pending) {
                if (pm.getTotalDeliveryCount() >= maxDeliveries) {
                    toDeadLetter.add(pm.getId());
                } else {
                    toReclaim.add(pm.getId());
                }
            }

            deadLetter(consumerName, claim(consumerName, toDeadLetter));
            List<MapRecord<String, Object, Object>> reclaimed = claim(consumerName, toReclaim);
            if (!reclaimed.isEmpty()) {
                log.info("[{}] Reclaimed {} pending records", consumerName, reclaimed.size());
                processBatch(consumerName, reclaimed);
            }
        } catch (Exception ex) {
            log.error("[{}] Failed to claim pending messages", consumerName, ex);
        }
    }

    private void deadLetter(String consumerName, List<MapRecord<String, Object, Object>> records) {
        for (MapRecord<String, Object, Object> record : records) {
            try {
                processBatch(consumerName, List.of(record));
            } catch (DataIntegrityViolationException ex) {
                moveToDlq(record, consumerName, "DATA_INTEGRITY_VIOLATION");
            } catch (Exception ex) {
                log.error("[{}] Last attempt failed, stop this round: id={}", consumerName, record.getId(), ex);
                return;
            }
        }
    }

    private List<MapRecord<String, Object, Object>> claim(String consumerName, List<RecordId> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return redisTemplate.opsForStream().claim(
                TicketRedisService.ORDER_STREAM_KEY, TicketRedisService.ORDER_GROUP_NAME, consumerName,
                Duration.ofMillis(claimMinIdleMs), ids.toArray(RecordId[]::new));
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ticketRedisService.ensureConsumerGroup();
        workerExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("stream-worker-", 1).factory());
        for (int i = 1; i <= concurrency; i++) {
            String consumerName = "worker-" + instanceId + "-" + i;
            workerExecutor.submit(() -> runLoop(consumerName));
        }
        log.info("TicketStreamWorker started (instance={}, concurrency={}, batchSize={})",
                instanceId, concurrency, BATCH_SIZE);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping stream workers (instance={})", instanceId);
        workerExecutor.shutdown();
        try {
            if (workerExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log.info("Stream workers stopped cleanly");
            } else {
                log.warn("Stream workers still running after {}s", SHUTDOWN_TIMEOUT_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private record ParsedOrder(RecordId recordId, String orderCode, String eventId, String userId, int quantity) {
    }

    public void runLoop(String consumerName) {
        while (running.get()) {
            try {
                List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                        Consumer.from(TicketRedisService.ORDER_GROUP_NAME, consumerName),
                        StreamReadOptions.empty().count(BATCH_SIZE).block(BLOCK_TIMEOUT),
                        StreamOffset.create(TicketRedisService.ORDER_STREAM_KEY, ReadOffset.lastConsumed())
                );
                if (records == null || records.isEmpty()) {
                    continue;
                }
                processBatch(consumerName, records);
            } catch (Exception ex) {
                if (!running.get()) {
                    break;
                }
                log.error("[{}] Worker loop failed", consumerName, ex);
                try {
                    Thread.sleep(ERROR_BACKOFF_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            log.info("[{}] Worker exited", consumerName);
        }
    }

    private void processBatch(String consumerName, List<MapRecord<String, Object, Object>> records) {
        long startMs = System.currentTimeMillis();
        List<ParsedOrder> validOrders = new ArrayList<>(records.size());

        for (MapRecord<String, Object, Object> record : records) {
            ParsedOrder order = tryParseOrder(record);
            if (order == null) {
                moveToDlq(record, consumerName, "INVALID_PAYLOAD");
            } else {
                validOrders.add(order);
            }
        }
        if (validOrders.isEmpty()) {
            return;
        }

        Map<String, Integer> soldByEvent = persistBatch(validOrders);
        ackAndDelete(validOrders.stream().map(ParsedOrder::recordId).toArray(RecordId[]::new));

        log.info("[{}] Processed batch: valid={}, invalid={}, soldByEvent={}, elapsed={}ms",
                consumerName, validOrders.size(), records.size() - validOrders.size(),
                soldByEvent, System.currentTimeMillis() - startMs);
    }

    private void moveToDlq(MapRecord<String, Object, Object> record, String consumerName, String reason) {
        Map<String, String> dlqBody = new LinkedHashMap<>();
        record.getValue().forEach((k, v) -> dlqBody.put(String.valueOf(k), String.valueOf(v)));
        dlqBody.put("originalId", record.getId().getValue());
        dlqBody.put("reason", reason);
        dlqBody.put("consumer", consumerName);
        dlqBody.put("failedAt", Instant.now().toString());

        redisTemplate.opsForStream().add(
                StreamRecords.string(dlqBody).withStreamKey(TicketRedisService.ORDER_DLQ_KEY));

        ackAndDelete(record.getId());
        log.warn("[{}] Moved record {} to DLQ: reason={}", consumerName, record.getId(), reason);
    }

    private void ackAndDelete(RecordId... ids) {
        redisTemplate.opsForStream().acknowledge(
                TicketRedisService.ORDER_STREAM_KEY, TicketRedisService.ORDER_GROUP_NAME, ids);
        redisTemplate.opsForStream().delete(TicketRedisService.ORDER_STREAM_KEY, ids);
    }

    private ParsedOrder tryParseOrder(MapRecord<String, Object, Object> record) {
        try {
            Map<Object, Object> body = record.getValue();
            String orderCode = textField(body, "orderCode");
            String eventId = textField(body, "eventId");
            String userId = textField(body, "userId");
            String rawQuantity = textField(body, "quantity");
            if (orderCode == null || eventId == null || userId == null || rawQuantity == null) {
                return null;
            }
            try {
                int quantity = Integer.parseInt(rawQuantity);
                return quantity > 0
                        ? new ParsedOrder(record.getId(), orderCode, eventId, userId, quantity)
                        : null;
            } catch (NumberFormatException ex) {
                return null;
            }
        } catch (Exception ex) {
            log.warn("Failed to parse record: id={}, value={}", record.getId(), record.getValue(), ex);
            return null;
        }
    }

    private String textField(Map<Object, Object> body, String name) {
        Object value = body.get(name);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() || text.length() > MAX_FIELD_LENGTH ? null : text;
    }


    public Map<String, Integer> persistBatch(List<ParsedOrder> orders) {
        Map<String, Integer> soldByEvent = new HashMap<>();
        int size = orders.size();
        String[] orderCodes = new String[size];
        String[] eventIds = new String[size];
        String[] userIds = new String[size];
        Integer[] quantities = new Integer[size];

        for (int i = 0; i < size; i++) {
            ParsedOrder order = orders.get(i);
            orderCodes[i] = order.orderCode();
            eventIds[i] = order.eventId();
            userIds[i] = order.userId();
            quantities[i] = order.quantity();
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
                locked as (
                        SELECT e.id, a.total_qty
                          FROM ticket_events e
                          JOIN agg a ON a.event_id = e.id
                          ORDER BY e.id
                          FOR UPDATE OF e
                ),
                updated AS (
                    UPDATE ticket_events e
                    SET remaining_stock = e.remaining_stock - l.total_qty
                    FROM locked l
                    WHERE e.id = l.id
                    RETURNING l.id AS event_id, l.total_qty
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
