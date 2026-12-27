package com.tomato.live.location;

import java.time.Instant;

public record NearbyRider(
        String riderId,
        double lat,
        double lng,
        double distanceKm,
        Instant updatedAt
) {}
