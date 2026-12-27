package com.tomato.live.realtime;

import java.time.Instant;
import java.util.Map;

public record TrackingEvent(
        String event,
        String orderId,
        String status,
        Instant timestamp,
        Map<String, Object> data
) {}
