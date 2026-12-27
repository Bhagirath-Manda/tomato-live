package com.tomato.live.eval;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.repositories.RestaurantRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.security.JwtService;
import com.tomato.live.security.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Hooks", description = "Automated evaluation test hooks (gated by ENABLE_EVAL_HOOKS env flag)")
public class EvalController {

    private final AppProperties properties;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final LocationService locationService;
    private final JwtService jwtService;

    public EvalController(AppProperties properties,
                          RiderRepository riderRepository,
                          RestaurantRepository restaurantRepository,
                          LocationService locationService,
                          JwtService jwtService) {
        this.properties = properties;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.locationService = locationService;
        this.jwtService = jwtService;
    }

    @PostMapping("/actors")
    @Transactional
    @Operation(summary = "Provision riders, restaurants, and customers with JWTs near a given coordinate")
    public ResponseEntity<EvalDtos.CreateActorsResponse> createActors(
            @Valid @RequestBody EvalDtos.CreateActorsRequest request
    ) {
        if (!properties.eval().enabled()) {
            throw ApiException.notFound("EVAL_DISABLED", "Eval hooks are disabled on this environment");
        }

        double baseLat = request.near() != null ? request.near().lat() : 12.9716;
        double baseLng = request.near() != null ? request.near().lng() : 77.5946;
        GeoUtils.validateCoordinates(baseLat, baseLng);

        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        Instant now = Instant.now();

        List<EvalDtos.RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < request.riders(); i++) {
            String id = UUID.randomUUID().toString();
            // Small deterministic jitter within ~500m so riders are distinct and near the requested point
            double jitterLat = ((i % 10) - 5) * 0.0005;
            double jitterLng = ((i / 10 % 10) - 5) * 0.0005;
            double lat = baseLat + jitterLat;
            double lng = baseLng + jitterLng;

            Rider rider = new Rider(id, "eval-rider-" + (i + 1), capacity);
            rider.setLastLocation(lat, lng, now);
            riderRepository.save(rider);
            locationService.seedRiderOnline(id, lat, lng, now);

            String token = jwtService.issueToken(id, id, "rider-" + id + "@eval.tomato.live", Role.RIDER);
            riders.add(new EvalDtos.RiderActor(id, token, capacity));
        }

        List<EvalDtos.RestaurantActor> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            String id = UUID.randomUUID().toString();
            double lat = baseLat + (i % 5) * 0.0008;
            double lng = baseLng + (i / 5 % 5) * 0.0008;
            restaurantRepository.save(new Restaurant(id, "eval-restaurant-" + (i + 1), lat, lng));

            String token = jwtService.issueToken(id, id, "restaurant-" + id + "@eval.tomato.live", Role.RESTAURANT);
            restaurants.add(new EvalDtos.RestaurantActor(id, token));
        }

        List<EvalDtos.CustomerActor> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            String id = UUID.randomUUID().toString();
            String token = jwtService.issueToken(id, id, "customer-" + id + "@eval.tomato.live", Role.CUSTOMER);
            customers.add(new EvalDtos.CustomerActor(id, token));
        }

        return ResponseEntity.ok(new EvalDtos.CreateActorsResponse(riders, restaurants, customers));
    }
}
