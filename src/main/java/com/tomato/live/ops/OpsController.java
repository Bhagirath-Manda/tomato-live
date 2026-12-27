package com.tomato.live.ops;

import com.tomato.live.dispatch.DispatchQueue;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.ratelimit.RateLimitFilter;
import com.tomato.live.realtime.TrackingPublisher;
import com.tomato.live.support.SupportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/ops")
@Tag(name = "Ops", description = "Operational metrics and delay classifications (admin only)")
public class OpsController {

    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationService locationService;
    private final DispatchQueue dispatchQueue;
    private final TrackingPublisher trackingPublisher;
    private final RateLimitFilter rateLimitFilter;
    private final SupportService supportService;

    public OpsController(OrderRepository orderRepository,
                         DispatchOfferRepository offerRepository,
                         LocationService locationService,
                         DispatchQueue dispatchQueue,
                         TrackingPublisher trackingPublisher,
                         RateLimitFilter rateLimitFilter,
                         SupportService supportService) {
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.locationService = locationService;
        this.dispatchQueue = dispatchQueue;
        this.trackingPublisher = trackingPublisher;
        this.rateLimitFilter = rateLimitFilter;
        this.supportService = supportService;
    }

    @GetMapping("/metrics")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Inspect live dispatch, location, SSE, and rate-limiter metrics")
    public ResponseEntity<Map<String, Object>> metrics() {
        Map<String, Object> orders = new LinkedHashMap<>();
        for (OrderStatus status : OrderStatus.values()) {
            orders.put(status.name(), orderRepository.countByStatus(status));
        }
        orders.put("READY_UNASSIGNED", orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY));

        Map<String, Object> offers = new LinkedHashMap<>();
        for (OfferStatus status : OfferStatus.values()) {
            offers.put(status.name(), offerRepository.countByStatus(status));
        }

        return ResponseEntity.ok(Map.of(
                "online_riders", locationService.onlineRiderCount(),
                "location_backend", locationService.storeBackendName(),
                "dispatch_queue_backend", dispatchQueue.backendName(),
                "dispatch_queue_depth", dispatchQueue.depth(),
                "sse_subscribers", trackingPublisher.activeSubscriberCount(),
                "orders", orders,
                "offers", offers,
                "rate_limit", rateLimitFilter.stats()
        ));
    }

    @GetMapping("/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Get classified delay reasons across all active orders")
    public ResponseEntity<Map<String, Object>> delays() {
        return ResponseEntity.ok(supportService.opsDelaySummary());
    }
}
