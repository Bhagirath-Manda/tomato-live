package com.tomato.live.support;

public record DelayClassification(
        String reason,
        String severity,
        String explanation,
        long elapsedSeconds
) {}
