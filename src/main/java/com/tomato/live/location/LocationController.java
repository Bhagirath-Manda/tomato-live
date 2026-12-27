package com.tomato.live.location;

import com.tomato.live.common.ApiException;
import com.tomato.live.security.Role;
import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider location ingestion and dispatch offer responses")
public class LocationController {

    private final LocationService locationService;

    public LocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest high-frequency rider GPS location ping (expected every 5 seconds)")
    public ResponseEntity<LocationDtos.LocationPingResponse> updateLocation(
            @PathVariable String id,
            @Valid @RequestBody LocationDtos.LocationPingRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        if (!principal.isAdmin() && !(principal.hasRole(Role.RIDER) && id.equals(principal.actorId()))) {
            throw ApiException.forbidden("FORBIDDEN", "Only the rider or an admin can update this location");
        }
        return ResponseEntity.ok(locationService.recordPing(id, request));
    }
}
