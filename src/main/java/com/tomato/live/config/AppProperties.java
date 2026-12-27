package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Payment payment,
        Eval eval,
        Redis redis,
        Location location,
        Dispatch dispatch,
        RateLimit rateLimit,
        Support support
) {
    public record Jwt(String secret, long expirationSeconds) {}
    public record Payment(String webhookSecret, long toleranceSeconds) {}
    public record Eval(boolean enabled) {}
    public record Redis(boolean enabled) {}
    public record Location(
            long offlineThresholdSeconds,
            long reaperIntervalMs,
            double averageSpeedKmh,
            long prepBufferSeconds
    ) {}
    public record Dispatch(
            double initialRadiusKm,
            double maxRadiusKm,
            long offerTimeoutSeconds,
            int workerThreads,
            long retryDelayMs,
            long sweeperIntervalMs,
            int maxCandidates
    ) {}
    public record RateLimit(
            boolean enabled,
            int defaultRequestsPerMinute,
            int locationRequestsPerMinute,
            int authRequestsPerMinute,
            int supportRequestsPerMinute,
            int evalRequestsPerMinute
    ) {}
    public record Support(
            String geminiApiKey,
            String geminiModel,
            String openaiApiKey,
            String openaiModel,
            int llmTimeoutMs,
            long prepDelayThresholdSeconds,
            long dispatchDelayThresholdSeconds,
            long deliveryDelayThresholdSeconds
    ) {}
}
