package com.tomato.live.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class SseTrackingService implements TrackingPublisher {

    public static final String REDIS_CHANNEL = "tomato:tracking:events";
    private static final Logger log = LoggerFactory.getLogger(SseTrackingService.class);

    private final ConcurrentHashMap<String, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;

    public SseTrackingService(ObjectMapper objectMapper,
                              ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplateProvider.getIfAvailable();
    }

    @Override
    public SseEmitter subscribe(String orderId, TrackingEvent initialSnapshot) {
        SseEmitter emitter = new SseEmitter(0L);
        Set<SseEmitter> set = subscribers.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet());
        set.add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        if (initialSnapshot != null) {
            sendToEmitter(orderId, emitter, initialSnapshot);
        }
        return emitter;
    }

    @Override
    public void publish(TrackingEvent event) {
        if (redisTemplate != null) {
            try {
                redisTemplate.convertAndSend(REDIS_CHANNEL, objectMapper.writeValueAsString(event));
                return;
            } catch (Exception ex) {
                log.debug("Redis tracking publish failed, falling back to local broadcast: {}", ex.getMessage());
            }
        }
        broadcastLocal(event);
    }

    public void broadcastLocal(TrackingEvent event) {
        Set<SseEmitter> set = subscribers.get(event.orderId());
        if (set == null || set.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : set) {
            sendToEmitter(event.orderId(), emitter, event);
        }
    }

    @Override
    public int activeSubscriberCount() {
        AtomicInteger total = new AtomicInteger();
        subscribers.values().forEach(s -> total.addAndGet(s.size()));
        return total.get();
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        for (var entry : subscribers.entrySet()) {
            String orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        }
    }

    private void sendToEmitter(String orderId, SseEmitter emitter, TrackingEvent event) {
        try {
            String payload = objectMapper.writeValueAsString(event);
            emitter.send(SseEmitter.event()
                    .name(event.event())
                    .data(payload));
        } catch (IOException | IllegalStateException ex) {
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set != null) {
            set.remove(emitter);
            if (set.isEmpty()) {
                subscribers.remove(orderId, set);
            }
        }
    }
}
