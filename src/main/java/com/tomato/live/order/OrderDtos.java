package com.tomato.live.order;

import com.tomato.live.domain.Order;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.RiderLocation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class OrderDtos {

    private OrderDtos() {}

    public record GeoPoint(double lat, double lng) {}

    public record OrderItemRequest(
            @NotBlank String name,
            @Min(1) int quantity,
            @DecimalMin("0.01") BigDecimal unitPrice
    ) {}

    public record CreateOrderRequest(
            @NotBlank String restaurantId,
            @Valid List<OrderItemRequest> items,
            @Valid GeoPoint deliveryLocation,
            Double deliveryLat,
            Double deliveryLng,
            @DecimalMin("0.01") BigDecimal total
    ) {}

    public record UpdateOrderStatusRequest(
            @NotBlank String status,
            String reason
    ) {}

    public record RiderLocationView(
            double lat,
            double lng,
            Double heading,
            Double speedMps,
            Instant updatedAt
    ) {}

    public record OrderResponse(
            String id,
            String customerId,
            String restaurantId,
            String riderId,
            String status,
            String paymentStatus,
            BigDecimal total,
            double pickupLat,
            double pickupLng,
            double deliveryLat,
            double deliveryLng,
            RiderLocationView riderLocation,
            long etaSeconds,
            String etaStage,
            String delayReason,
            String cancellationReason,
            int dispatchAttempts,
            Instant createdAt,
            Instant updatedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt
    ) {
        public static OrderResponse from(Order o, RiderLocation riderLoc, LocationService.EtaInfo eta) {
            RiderLocationView locView = riderLoc == null ? null : new RiderLocationView(
                    riderLoc.lat(), riderLoc.lng(), riderLoc.heading(), riderLoc.speedMps(), riderLoc.updatedAt()
            );
            return new OrderResponse(
                    o.getId(),
                    o.getCustomerId(),
                    o.getRestaurantId(),
                    o.getRiderId(),
                    o.getStatus().name(),
                    o.getPaymentStatus().name(),
                    o.getTotal(),
                    o.getPickupLat(),
                    o.getPickupLng(),
                    o.getDeliveryLat(),
                    o.getDeliveryLng(),
                    locView,
                    eta.etaSeconds(),
                    eta.stage(),
                    o.getDelayReason(),
                    o.getCancellationReason(),
                    o.getDispatchAttempts(),
                    o.getCreatedAt(),
                    o.getUpdatedAt(),
                    o.getAcceptedAt(),
                    o.getReadyAt(),
                    o.getAssignedAt(),
                    o.getPickedUpAt(),
                    o.getDeliveredAt(),
                    o.getCancelledAt()
            );
        }
    }
}
