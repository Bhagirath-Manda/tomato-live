package com.tomato.live.dispatch;

import java.time.Instant;

public record DispatchTask(
        String orderId,
        int attempt,
        Instant enqueuedAt
) {}
