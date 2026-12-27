package com.tomato.live.support;

import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderStatus;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.RiderLocation;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strictly read-only DB-backed tools exposed to the AI support agent.
 * Every fact returned to customers or ops comes directly from these tool calls.
 */
@Component
public class OrderSupportTools {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationService locationService;
    private final AppProperties properties;

    public OrderSupportTools(OrderRepository orderRepository,
                             RiderRepository riderRepository,
                             DispatchOfferRepository offerRepository,
                             LocationService locationService,
                             AppProperties properties) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationService = locationService;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderStatus(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("total", order.getTotal());
        out.put("restaurant_id", order.getRestaurantId());
        out.put("rider_id", order.getRiderId());
        out.put("dispatch_attempts", order.getDispatchAttempts());
        out.put("created_at", order.getCreatedAt().toString());
        if (order.getAcceptedAt() != null) out.put("accepted_at", order.getAcceptedAt().toString());
        if (order.getReadyAt() != null) out.put("ready_at", order.getReadyAt().toString());
        if (order.getAssignedAt() != null) out.put("assigned_at", order.getAssignedAt().toString());
        if (order.getPickedUpAt() != null) out.put("picked_up_at", order.getPickedUpAt().toString());
        if (order.getDeliveredAt() != null) out.put("delivered_at", order.getDeliveredAt().toString());
        if (order.getCancelledAt() != null) out.put("cancelled_at", order.getCancelledAt().toString());
        if (order.getCancellationReason() != null) out.put("cancellation_reason", order.getCancellationReason());
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getDeliveryTracking(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("found", false, "order_id", orderId);
        }
        RiderLocation loc = order.getRiderId() != null
                ? locationService.getRiderLocation(order.getRiderId()).orElse(null)
                : null;
        LocationService.EtaInfo eta = locationService.computeEta(order, loc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("eta_seconds", eta.etaSeconds());
        out.put("eta_minutes", Math.max(1, Math.round(eta.etaSeconds() / 60.0)));
        out.put("eta_stage", eta.stage());
        out.put("distance_km", Math.round(eta.distanceKm() * 100.0) / 100.0);

        if (order.getRiderId() != null) {
            out.put("rider_id", order.getRiderId());
            Rider rider = riderRepository.findById(order.getRiderId()).orElse(null);
            if (rider != null) {
                out.put("rider_status", rider.getStatus().name());
                if (rider.getLastSeenAt() != null) {
                    out.put("rider_last_seen_seconds_ago",
                            Math.max(0, Duration.between(rider.getLastSeenAt(), Instant.now()).getSeconds()));
                }
            }
            if (loc != null) {
                out.put("rider_lat", loc.lat());
                out.put("rider_lng", loc.lng());
                out.put("rider_last_ping_seconds_ago",
                        Math.max(0, Duration.between(loc.updatedAt(), Instant.now()).getSeconds()));
            }
        }
        return out;
    }

    @Transactional(readOnly = true)
    public DelayClassification classifyDelayReason(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return new DelayClassification("ORDER_NOT_FOUND", "UNKNOWN", "Order does not exist.", 0);
        }

        Instant now = Instant.now();
        long elapsed = Duration.between(order.getCreatedAt(), now).getSeconds();
        var cfg = properties.support();

        if (order.getStatus() == OrderStatus.DELIVERED) {
            long totalDuration = order.getDeliveredAt() != null
                    ? Duration.between(order.getCreatedAt(), order.getDeliveredAt()).getSeconds()
                    : elapsed;
            return new DelayClassification("ORDER_DELIVERED", "NONE",
                    "Order has already been delivered in " + (totalDuration / 60) + "m " + (totalDuration % 60) + "s.",
                    totalDuration);
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            String detail = order.getCancellationReason() != null
                    ? "Reason: " + order.getCancellationReason()
                    : "No cancellation reason recorded.";
            return new DelayClassification("ORDER_CANCELLED", "NONE",
                    "Order was cancelled. " + detail, elapsed);
        }

        if (order.getStatus() == OrderStatus.PLACED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            String explanation = order.getPaymentStatus() == PaymentStatus.FAILED
                    ? "Payment failed, so the restaurant has not accepted the order yet."
                    : "Waiting for payment confirmation before the restaurant can accept the order.";
            return new DelayClassification("PAYMENT_PENDING", elapsed > 120 ? "MEDIUM" : "LOW", explanation, elapsed);
        }

        if (order.getStatus() == OrderStatus.ACCEPTED) {
            long prepElapsed = order.getAcceptedAt() != null
                    ? Duration.between(order.getAcceptedAt(), now).getSeconds()
                    : elapsed;
            if (prepElapsed > cfg.prepDelayThresholdSeconds()) {
                return new DelayClassification("RESTAURANT_PREP_DELAY", "HIGH",
                        "The restaurant has been preparing the order for " + (prepElapsed / 60)
                                + " minutes, exceeding the expected prep window.", prepElapsed);
            }
            return new DelayClassification("PREPARING_ON_TIME", "NONE",
                    "The restaurant is currently preparing your order (" + (prepElapsed / 60) + "m elapsed).", prepElapsed);
        }

        if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
            long waitSec = order.getReadyAt() != null
                    ? Duration.between(order.getReadyAt(), now).getSeconds()
                    : elapsed;
            List<DispatchOffer> offers = offerRepository.findByOrderId(orderId);
            long expiredCount = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
            long rejectedCount = offers.stream().filter(o -> o.getStatus() == OfferStatus.REJECTED).count();
            boolean hasPending = offers.stream().anyMatch(o -> o.getStatus() == OfferStatus.PENDING);

            if (expiredCount > 0 || rejectedCount > 0 || "OFFER_TIMEOUT_RETRY".equals(order.getDelayReason())) {
                return new DelayClassification("OFFER_TIMEOUT_RETRY", waitSec > cfg.dispatchDelayThresholdSeconds() ? "HIGH" : "MEDIUM",
                        "Dispatch is re-offering the order to the next nearest rider after "
                                + expiredCount + " expired and " + rejectedCount + " declined offer(s).", waitSec);
            }
            if (!hasPending || "NO_RIDER_AVAILABLE".equals(order.getDelayReason())) {
                return new DelayClassification("NO_RIDER_AVAILABLE", waitSec > cfg.dispatchDelayThresholdSeconds() ? "HIGH" : "MEDIUM",
                        "Order is ready at the restaurant, waiting for a nearby available rider with spare capacity.", waitSec);
            }
            return new DelayClassification("AWAITING_RIDER_ACCEPTANCE", "LOW",
                    "Order is ready and has an active offer sent to the nearest available rider.", waitSec);
        }

        if (order.getRiderId() != null) {
            Rider rider = riderRepository.findById(order.getRiderId()).orElse(null);
            RiderLocation loc = locationService.getRiderLocation(order.getRiderId()).orElse(null);
            boolean riderOffline = rider != null && rider.getStatus() == RiderStatus.OFFLINE;
            boolean staleLocation = loc == null
                    || Duration.between(loc.updatedAt(), now).getSeconds() > properties.location().offlineThresholdSeconds();

            if (riderOffline || staleLocation) {
                return new DelayClassification("RIDER_OFFLINE", "HIGH",
                        "The assigned rider has not sent a GPS ping within the last "
                                + properties.location().offlineThresholdSeconds() + " seconds.", elapsed);
            }

            if (elapsed > cfg.deliveryDelayThresholdSeconds()) {
                return new DelayClassification("DELIVERY_IN_PROGRESS_DELAYED", "MEDIUM",
                        "The rider is online and actively heading toward the destination, though total order time is above target.",
                        elapsed);
            }
            return new DelayClassification("ON_TIME", "NONE",
                    order.getStatus() == OrderStatus.PICKED_UP
                            ? "Order is picked up and the rider is on the way on schedule."
                            : "Rider is assigned and heading to the restaurant for pickup.",
                    elapsed);
        }

        return new DelayClassification("ON_TIME", "NONE",
                "Order is currently " + order.getStatus().name() + " and progressing normally.", elapsed);
    }
}
