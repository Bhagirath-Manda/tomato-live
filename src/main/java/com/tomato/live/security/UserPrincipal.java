package com.tomato.live.security;

public record UserPrincipal(
        String id,
        String actorId,
        String email,
        Role role
) {
    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    public boolean hasRole(Role target) {
        return role == target;
    }
}
