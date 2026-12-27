package com.tomato.live.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "payment_events")
public class PaymentEvent {

    @Id
    @Column(name = "event_id", length = 128)
    private String eventId;

    @Column(name = "order_id", nullable = false, length = 36)
    private String orderId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected PaymentEvent() {}

    public PaymentEvent(String eventId, String orderId, String eventType, BigDecimal amount, String payloadHash) {
        this.eventId = eventId;
        this.orderId = orderId;
        this.eventType = eventType;
        this.amount = amount;
        this.payloadHash = payloadHash;
        this.processedAt = Instant.now();
    }

    public String getEventId() { return eventId; }
    public String getOrderId() { return orderId; }
    public String getEventType() { return eventType; }
    public BigDecimal getAmount() { return amount; }
    public String getPayloadHash() { return payloadHash; }
    public Instant getProcessedAt() { return processedAt; }
}
