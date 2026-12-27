package com.tomato.live.location;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Production Redis GEO location store.
 * - GEOADD riders:geo lng lat riderId  (O(log N) hot-path write)
 * - ZADD riders:last_seen epochMs riderId (efficient offline detection)
 * - HSET riders:meta riderId JSON (heading, speed, timestamp)
 */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
public class RedisLocationStore implements LocationStore {

    private static final String GEO_KEY = "riders:geo";
    private static final String LAST_SEEN_KEY = "riders:last_seen";
    private static final String META_KEY = "riders:meta";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public RedisLocationStore(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    @Override
    public void updateLocation(RiderLocation location) {
        String riderId = location.riderId();
        redis.opsForGeo().add(GEO_KEY, new Point(location.lng(), location.lat()), riderId);
        redis.opsForZSet().add(LAST_SEEN_KEY, riderId, (double) location.updatedAt().toEpochMilli());
        try {
            redis.opsForHash().put(META_KEY, riderId, objectMapper.writeValueAsString(location));
        } catch (Exception ignored) {
            // Core geo + last_seen index already updated
        }
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        Object raw = redis.opsForHash().get(META_KEY, riderId);
        if (raw == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(raw.toString(), RiderLocation.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override
    public List<NearbyRider> findNearestRiders(double lat, double lng, double radiusKm, int limit, Instant activeSince) {
        Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
        RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                .includeCoordinates()
                .includeDistance()
                .sortAscending()
                .limit(Math.max(limit * 2, limit));

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = redis.opsForGeo().radius(GEO_KEY, area, args);
        if (results == null) {
            return List.of();
        }

        double minEpochMs = activeSince.toEpochMilli();
        List<NearbyRider> riders = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results) {
            String riderId = result.getContent().getName();
            Double lastSeenScore = redis.opsForZSet().score(LAST_SEEN_KEY, riderId);
            if (lastSeenScore == null || lastSeenScore < minEpochMs) {
                continue;
            }
            Point p = result.getContent().getPoint();
            double distanceKm = result.getDistance() != null ? result.getDistance().getValue() : 0.0;
            riders.add(new NearbyRider(
                    riderId,
                    p != null ? p.getY() : lat,
                    p != null ? p.getX() : lng,
                    distanceKm,
                    Instant.ofEpochMilli(lastSeenScore.longValue())
            ));
        }

        riders.sort(Comparator.comparingDouble(NearbyRider::distanceKm));
        return riders.size() > limit ? riders.subList(0, limit) : riders;
    }

    @Override
    public List<String> evictSilentRiders(Instant activeSince) {
        double maxScore = activeSince.toEpochMilli() - 1;
        Set<String> silent = redis.opsForZSet().rangeByScore(LAST_SEEN_KEY, Double.NEGATIVE_INFINITY, maxScore);
        if (silent == null || silent.isEmpty()) {
            return List.of();
        }
        List<String> evicted = new ArrayList<>(silent);
        String[] stringMembers = evicted.toArray(String[]::new);
        Object[] hashMembers = evicted.toArray();
        redis.opsForGeo().remove(GEO_KEY, stringMembers);
        redis.opsForZSet().remove(LAST_SEEN_KEY, hashMembers);
        redis.opsForHash().delete(META_KEY, hashMembers);
        return evicted;
    }

    @Override
    public long activeRiderCount(Instant activeSince) {
        Long count = redis.opsForZSet().count(LAST_SEEN_KEY, activeSince.toEpochMilli(), Double.POSITIVE_INFINITY);
        return count != null ? count : 0L;
    }

    @Override
    public void clear() {
        redis.delete(List.of(GEO_KEY, LAST_SEEN_KEY, META_KEY));
    }

    @Override
    public String backendName() {
        return "redis-geo";
    }
}
