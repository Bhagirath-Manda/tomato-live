package com.tomato.live.location;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface LocationStore {

    void updateLocation(RiderLocation location);

    Optional<RiderLocation> getLocation(String riderId);

    List<NearbyRider> findNearestRiders(double lat, double lng, double radiusKm, int limit, Instant activeSince);

    List<String> evictSilentRiders(Instant activeSince);

    long activeRiderCount(Instant activeSince);

    void clear();

    String backendName();
}
