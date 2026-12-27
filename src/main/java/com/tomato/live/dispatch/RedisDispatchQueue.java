package com.tomato.live.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisDispatchQueue implements DispatchQueue {

    private static final String QUEUE_KEY = "dispatch:queue";
    private static final Logger log = LoggerFactory.getLogger(RedisDispatchQueue.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService delayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "redis-dispatch-delay-scheduler");
        t.setDaemon(true);
        return t;
    });

    public RedisDispatchQueue(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    @Override
    public void enqueue(DispatchTask task) {
        try {
            String json = objectMapper.writeValueAsString(task);
            redis.opsForList().leftPush(QUEUE_KEY, json);
        } catch (Exception ex) {
            log.error("Failed to enqueue dispatch task for order {}", task.orderId(), ex);
        }
    }

    @Override
    public void enqueueDelayed(DispatchTask task, long delayMs) {
        if (delayMs <= 0) {
            enqueue(task);
            return;
        }
        delayScheduler.schedule(() -> enqueue(task), delayMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public Optional<DispatchTask> poll(long timeout, TimeUnit unit) throws InterruptedException {
        try {
            String json = redis.opsForList().rightPop(QUEUE_KEY, Duration.ofMillis(unit.toMillis(timeout)));
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, DispatchTask.class));
        } catch (Exception ex) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Interrupted while polling Redis dispatch queue");
            }
            log.warn("Error polling Redis dispatch queue: {}", ex.getMessage());
            Thread.sleep(250);
            return Optional.empty();
        }
    }

    @Override
    public int depth() {
        Long size = redis.opsForList().size(QUEUE_KEY);
        return size != null ? size.intValue() : 0;
    }

    @Override
    public String backendName() {
        return "redis-list-queue";
    }

    @PreDestroy
    public void shutdown() {
        delayScheduler.shutdownNow();
    }
}
