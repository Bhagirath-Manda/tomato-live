package com.tomato.live.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(
        name = "orders",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_orders_customer_idempotency", columnNames = {"customer_id", "idempotency_key"})
        }
)
public class Order {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "customer_id", nullable = false, length = 36)
    private String customerId;

    @Column(name = "restaurant_id", nullable = false, length = 36)
    private String restaurantId;

    @Column(name = "rider_id", length = 36)
    private String riderId;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private OrderStatus status = OrderStatus.PLACED;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", nullable = false, length = 32)
    private PaymentStatus paymentStatus = PaymentStatus.PENDING;

    @Column(name = "payment_ref", length = 128)
    private String paymentRef;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal total;

    @Column(name = "items_json", columnDefinition = "TEXT")
    private String itemsJson;

    @Column(name = "pickup_lat", nullable = false)
    private double pickupLat;

    @Column(name = "pickup_lng", nullable = false)
    private double pickupLng;

    @Column(name = "delivery_lat", nullable = false)
    private double deliveryLat;

    @Column(name = "delivery_lng", nullable = false)
    private double deliveryLng;

    @Column(name = "cancellation_reason", length = 500)
    private String cancellationReason;

    @Column(name = "delay_reason", length = 64)
    private String delayReason;

    @Column(name = "dispatch_attempts", nullable = false)
    private int dispatchAttempts = 0;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "accepted_at")
    private Instant acceptedAt;

    @Column(name = "ready_at")
    private Instant readyAt;

    @Column(name = "assigned_at")
    private Instant assignedAt;

    @Column(name = "picked_up_at")
    private Instant pickedUpAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    protected Order() {}

    public Order(String id,
                 String customerId,
                 String restaurantId,
                 String idempotencyKey,
                 BigDecimal total,
                 String itemsJson,
                 double pickupLat,
                 double pickupLng,
                 double deliveryLat,
                 double deliveryLng) {
        Instant now = Instant.now();
        this.id = id;
        this.customerId = customerId;
        this.restaurantId = restaurantId;
        this.idempotencyKey = idempotencyKey;
        this.status = OrderStatus.PLACED;
        this.paymentStatus = PaymentStatus.PENDING;
        this.total = total;
        this.itemsJson = itemsJson;
        this.pickupLat = pickupLat;
        this.pickupLng = pickupLng;
        this.deliveryLat = deliveryLat;
        this.deliveryLng = deliveryLng;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getId() { return id; }
    public String getCustomerId() { return customerId; }
    public String getRestaurantId() { return restaurantId; }
    public String getRiderId() { return riderId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public OrderStatus getStatus() { return status; }
    public PaymentStatus getPaymentStatus() { return paymentStatus; }
    public String getPaymentRef() { return paymentRef; }
    public BigDecimal getTotal() { return total; }
    public String getItemsJson() { return itemsJson; }
    public double getPickupLat() { return pickupLat; }
    public double getPickupLng() { return pickupLng; }
    public double getDeliveryLat() { return deliveryLat; }
    public double getDeliveryLng() { return deliveryLng; }
    public String getCancellationReason() { return cancellationReason; }
    public String getDelayReason() { return delayReason; }
    public int getDispatchAttempts() { return dispatchAttempts; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getAcceptedAt() { return acceptedAt; }
    public Instant getReadyAt() { return readyAt; }
    public Instant getAssignedAt() { return assignedAt; }
    public Instant getPickedUpAt() { return pickedUpAt; }
    public Instant getDeliveredAt() { return deliveredAt; }
    public Instant getCancelledAt() { return cancelledAt; }

    public void setPaymentStatus(PaymentStatus paymentStatus) {
        this.paymentStatus = paymentStatus;
        this.updatedAt = Instant.now();
    }

    public void setPaymentRef(String paymentRef) {
        this.paymentRef = paymentRef;
    }

    public void setDelayReason(String delayReason) {
        this.delayReason = delayReason;
        this.updatedAt = Instant.now();
    }

    public void incrementDispatchAttempts() {
        this.dispatchAttempts += 1;
        this.updatedAt = Instant.now();
    }

    public void markRiderAssigned(String riderId, Instant assignedAt) {
        this.riderId = riderId;
        this.assignedAt = assignedAt;
        this.updatedAt = assignedAt;
    }

    public void applyTransition(OrderStatus next, String reason) {
        Instant now = Instant.now();
        this.status = next;
        this.updatedAt = now;
        switch (next) {
            case ACCEPTED -> this.acceptedAt = now;
            case READY -> this.readyAt = now;
            case PICKED_UP -> this.pickedUpAt = now;
            case DELIVERED -> this.deliveredAt = now;
            case CANCELLED -> {
                this.cancelledAt = now;
                this.cancellationReason = reason;
            }
            default -> {}
        }
    }
}
