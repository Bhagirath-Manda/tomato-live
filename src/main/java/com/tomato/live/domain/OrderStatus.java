package com.tomato.live.domain;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    public static OrderStatus fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Order status cannot be blank");
        }
        return OrderStatus.valueOf(raw.trim().toUpperCase());
    }
}
