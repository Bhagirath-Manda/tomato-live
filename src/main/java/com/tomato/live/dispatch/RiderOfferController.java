package com.tomato.live.dispatch;

import com.tomato.live.common.ApiException;
import com.tomato.live.security.Role;
import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider location ingestion and dispatch offer responses")
public class RiderOfferController {

    private final DispatchService dispatchService;

    public RiderOfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for a rider")
    public ResponseEntity<Map<String, Object>> getOffers(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        assertRiderOrAdmin(id, principal);
        List<Map<String, Object>> offers = dispatchService.getPendingOffersForRider(id);
        return ResponseEntity.ok(Map.of("offers", offers));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a pending dispatch offer atomically before timeout")
    public ResponseEntity<Map<String, Object>> acceptOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        assertRiderOrAdmin(id, principal);
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Reject a pending dispatch offer and trigger immediate re-dispatch")
    public ResponseEntity<Map<String, Object>> rejectOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        assertRiderOrAdmin(id, principal);
        return ResponseEntity.ok(dispatchService.rejectOffer(id, offerId));
    }

    private void assertRiderOrAdmin(String riderId, UserPrincipal principal) {
        if (!principal.isAdmin() && !(principal.hasRole(Role.RIDER) && riderId.equals(principal.actorId()))) {
            throw ApiException.forbidden("FORBIDDEN", "Only the rider or an admin can access these offers");
        }
    }
}
