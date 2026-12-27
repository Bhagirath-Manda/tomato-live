package com.tomato.live.location;

import com.tomato.live.common.GeoUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free in-memory spatial grid index (~5.5km grid cells) for high-frequency
 * location writes and fast radius-bounded nearest-rider queries when Redis is disabled.
 */
@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryLocationStore implements LocationStore {

    private static final double CELL_DEGREES = 0.05; // ~5.5 km at the equator

    private final ConcurrentHashMap<String, RiderLocation> locations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<String>> gridCells = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> riderCell = new ConcurrentHashMap<>();

    @Override
    public void updateLocation(RiderLocation location) {
        String riderId = location.riderId();
        long newCell = cellKey(location.lat(), location.lng());
        Long previousCell = riderCell.put(riderId, newCell);

        locations.put(riderId, location);

        if (previousCell != null && previousCell != newCell) {
            Set<String> prevSet = gridCells.get(previousCell);
            if (prevSet != null) {
                prevSet.remove(riderId);
                if (prevSet.isEmpty()) {
                    gridCells.remove(previousCell, prevSet);
                }
            }
        }
        gridCells.computeIfAbsent(newCell, k -> ConcurrentHashMap.newKeySet()).add(riderId);
    }

    @Override
    public Optional<RiderLocation> getLocation(String riderId) {
        return Optional.ofNullable(locations.get(riderId));
    }

    @Override
    public List<NearbyRider> findNearestRiders(double lat, double lng, double radiusKm, int limit, Instant activeSince) {
        int latCell = toLatCell(lat);
        int lngCell = toLngCell(lng);

        double latDelta = radiusKm / 111.0;
        double cosLat = Math.max(0.1, Math.abs(Math.cos(Math.toRadians(lat))));
        double lngDelta = radiusKm / (111.0 * cosLat);

        int latSpan = Math.max(1, (int) Math.ceil(latDelta / CELL_DEGREES));
        int lngSpan = Math.max(1, (int) Math.ceil(lngDelta / CELL_DEGREES));

        List<NearbyRider> candidates = new ArrayList<>();
        for (int dy = -latSpan; dy <= latSpan; dy++) {
            for (int dx = -lngSpan; dx <= lngSpan; dx++) {
                Set<String> bucket = gridCells.get(pack(latCell + dy, lngCell + dx));
                if (bucket == null || bucket.isEmpty()) {
                    continue;
                }
                for (String riderId : bucket) {
                    RiderLocation loc = locations.get(riderId);
                    if (loc == null || loc.updatedAt().isBefore(activeSince)) {
                        continue;
                    }
                    double distanceKm = GeoUtils.haversineKm(lat, lng, loc.lat(), loc.lng());
                    if (distanceKm <= radiusKm) {
                        candidates.add(new NearbyRider(riderId, loc.lat(), loc.lng(), distanceKm, loc.updatedAt()));
                    }
                }
            }
        }

        candidates.sort(Comparator.comparingDouble(NearbyRider::distanceKm));
        if (candidates.size() > limit) {
            return new ArrayList<>(candidates.subList(0, limit));
        }
        return candidates;
    }

    @Override
    public List<String> evictSilentRiders(Instant activeSince) {
        List<String> evicted = new ArrayList<>();
        for (var entry : locations.entrySet()) {
            RiderLocation loc = entry.getValue();
            if (loc.updatedAt().isBefore(activeSince)) {
                String riderId = entry.getKey();
                if (locations.remove(riderId, loc)) {
                    evicted.add(riderId);
                    Long cell = riderCell.remove(riderId);
                    if (cell != null) {
                        Set<String> bucket = gridCells.get(cell);
                        if (bucket != null) {
                            bucket.remove(riderId);
                            if (bucket.isEmpty()) {
                                gridCells.remove(cell, bucket);
                            }
                        }
                    }
                }
            }
        }
        return evicted;
    }

    @Override
    public long activeRiderCount(Instant activeSince) {
        long count = 0;
        for (RiderLocation loc : locations.values()) {
            if (!loc.updatedAt().isBefore(activeSince)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public void clear() {
        locations.clear();
        gridCells.clear();
        riderCell.clear();
    }

    @Override
    public String backendName() {
        return "in-memory-spatial-grid";
    }

    private static int toLatCell(double lat) {
        return (int) Math.floor((lat + 90.0) / CELL_DEGREES);
    }

    private static int toLngCell(double lng) {
        return (int) Math.floor((lng + 180.0) / CELL_DEGREES);
    }

    private static long cellKey(double lat, double lng) {
        return pack(toLatCell(lat), toLngCell(lng));
    }

    private static long pack(int latCell, int lngCell) {
        return (((long) latCell) << 32) ^ (lngCell & 0xffffffffL);
    }
}
