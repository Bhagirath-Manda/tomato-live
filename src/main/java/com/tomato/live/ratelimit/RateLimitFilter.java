package com.tomato.live.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ErrorResponse;
import com.tomato.live.config.AppProperties;
import com.tomato.live.security.UserPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_SECONDS = 60L;

    private static final DefaultRedisScript<Long> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return current
            """,
            Long.class
    );

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final ConcurrentHashMap<String, WindowCounter> localCounters = new ConcurrentHashMap<>();
    private final AtomicLong totalAllowed = new AtomicLong();
    private final AtomicLong totalRejected = new AtomicLong();
    private final AtomicLong lastCleanupEpoch = new AtomicLong(Instant.now().getEpochSecond());

    public RateLimitFilter(AppProperties properties,
                           ObjectMapper objectMapper,
                           ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.redisTemplate = properties.redis().enabled() ? redisTemplateProvider.getIfAvailable() : null;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.rateLimit().enabled()) {
            return true;
        }
        String path = request.getRequestURI();
        return path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/actuator/")
                || path.equals("/api/payments/webhook");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String bucket = resolveBucket(path);
        int limit = resolveLimit(bucket);
        String subject = resolveSubject(request);

        long nowEpoch = Instant.now().getEpochSecond();
        long windowId = nowEpoch / WINDOW_SECONDS;
        long resetAt = (windowId + 1) * WINDOW_SECONDS;
        String key = "rl:" + bucket + ":" + subject + ":" + windowId;

        long count = incrementCounter(key, nowEpoch);
        long remaining = Math.max(0L, limit - count);

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        response.setHeader("X-RateLimit-Reset", String.valueOf(resetAt));

        if (count > limit) {
            totalRejected.incrementAndGet();
            long retryAfter = Math.max(1L, resetAt - nowEpoch);
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ErrorResponse err = ErrorResponse.of(
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    "RATE_LIMIT_EXCEEDED",
                    "Too many requests. Please retry after " + retryAfter + " seconds.",
                    path,
                    Map.of("limit_per_minute", limit, "retry_after_seconds", retryAfter)
            );
            objectMapper.writeValue(response.getOutputStream(), err);
            return;
        }

        totalAllowed.incrementAndGet();
        filterChain.doFilter(request, response);
    }

    public Map<String, Object> stats() {
        return Map.of(
                "enabled", properties.rateLimit().enabled(),
                "mode", redisTemplate != null ? "redis" : "in-memory",
                "allowed_requests", totalAllowed.get(),
                "rejected_requests", totalRejected.get()
        );
    }

    private long incrementCounter(String key, long nowEpoch) {
        if (redisTemplate != null) {
            try {
                Long val = redisTemplate.execute(FIXED_WINDOW_SCRIPT, List.of(key), String.valueOf(WINDOW_SECONDS + 5));
                if (val != null) {
                    return val;
                }
            } catch (Exception ignored) {
                // Fall back to in-memory counter if Redis is transiently unreachable
            }
        }
        cleanupOldBucketsIfNeeded(nowEpoch);
        WindowCounter counter = localCounters.computeIfAbsent(key, k -> new WindowCounter(nowEpoch));
        return counter.count.incrementAndGet();
    }

    private void cleanupOldBucketsIfNeeded(long nowEpoch) {
        long last = lastCleanupEpoch.get();
        if (nowEpoch - last >= WINDOW_SECONDS && lastCleanupEpoch.compareAndSet(last, nowEpoch)) {
            long cutoff = nowEpoch - (WINDOW_SECONDS * 2);
            localCounters.entrySet().removeIf(entry -> entry.getValue().createdAt < cutoff);
        }
    }

    private String resolveBucket(String path) {
        if (path.startsWith("/api/riders/") && path.endsWith("/location")) {
            return "location";
        }
        if (path.startsWith("/api/auth/")) {
            return "auth";
        }
        if (path.startsWith("/api/support/")) {
            return "support";
        }
        if (path.startsWith("/api/eval/")) {
            return "eval";
        }
        return "default";
    }

    private int resolveLimit(String bucket) {
        var rl = properties.rateLimit();
        return switch (bucket) {
            case "location" -> rl.locationRequestsPerMinute();
            case "auth" -> rl.authRequestsPerMinute();
            case "support" -> rl.supportRequestsPerMinute();
            case "eval" -> rl.evalRequestsPerMinute();
            default -> rl.defaultRequestsPerMinute();
        };
    }

    private String resolveSubject(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof UserPrincipal principal) {
            return "u:" + principal.actorId();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private static final class WindowCounter {
        final long createdAt;
        final AtomicInteger count = new AtomicInteger(0);

        WindowCounter(long createdAt) {
            this.createdAt = createdAt;
        }
    }
}
