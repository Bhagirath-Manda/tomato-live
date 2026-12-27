package com.tomato.live.security;

public enum Role {
    CUSTOMER,
    RESTAURANT,
    RIDER,
    ADMIN;

    public static Role fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Role cannot be blank");
        }
        return Role.valueOf(raw.trim().toUpperCase());
    }
}
