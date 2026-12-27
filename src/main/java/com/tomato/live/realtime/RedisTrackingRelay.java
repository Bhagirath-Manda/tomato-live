package com.tomato.live.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

@Configuration
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisTrackingRelay {

    private static final Logger log = LoggerFactory.getLogger(RedisTrackingRelay.class);

    @Bean
    public RedisMessageListenerContainer trackingListenerContainer(
            RedisConnectionFactory connectionFactory,
            SseTrackingService sseTrackingService,
            ObjectMapper objectMapper
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> {
            try {
                String json = new String(message.getBody(), StandardCharsets.UTF_8);
                TrackingEvent event = objectMapper.readValue(json, TrackingEvent.class);
                sseTrackingService.broadcastLocal(event);
            } catch (Exception ex) {
                log.warn("Failed to relay Redis tracking event: {}", ex.getMessage());
            }
        }, new ChannelTopic(SseTrackingService.REDIS_CHANNEL));
        return container;
    }
}
