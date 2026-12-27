package com.tomato.live.eval;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import java.util.List;

public final class EvalDtos {

    private EvalDtos() {}

    public record NearLocation(
            @Min(-90) @Max(90) double lat,
            @Min(-180) @Max(180) double lng
    ) {}

    public record CreateActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(200) int restaurants,
            @Min(0) @Max(500) int customers,
            NearLocation near,
            @Min(1) @Max(20) Integer riderCapacity
    ) {}

    public record RiderActor(String id, String token, int capacity) {}
    public record RestaurantActor(String id, String token) {}
    public record CustomerActor(String id, String token) {}

    public record CreateActorsResponse(
            List<RiderActor> riders,
            List<RestaurantActor> restaurants,
            List<CustomerActor> customers
    ) {}
}
