package com.tomato.live.realtime;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public interface TrackingPublisher {
    SseEmitter subscribe(String orderId, TrackingEvent initialSnapshot);
    void publish(TrackingEvent event);
    int activeSubscriberCount();
}
