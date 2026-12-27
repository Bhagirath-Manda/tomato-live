package com.tomato.live.location;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;

public final class LocationDtos {

    private LocationDtos() {}

    public record LocationPingRequest(
            @NotNull @Min(-90) @Max(90) Double lat,
            @NotNull @Min(-180) @Max(180) Double lng,
            Double heading,
            Double speedMps
    ) {}

    public record LocationPingResponse(
            String riderId,
            String status,
            double lat,
            double lng,
            Instant updatedAt,
            int trackedOrdersUpdated
    ) {}
}
