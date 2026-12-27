package com.tomato.live.location;

import java.time.Instant;

public record RiderLocation(
        String riderId,
        double lat,
        double lng,
        Double heading,
        Double speedMps,
        Instant updatedAt
) {}
