package com.tomato.live.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private int capacity = 2;

    @Column(name = "active_order_count", nullable = false)
    private int activeOrderCount = 0;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private RiderStatus status = RiderStatus.OFFLINE;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    protected Rider() {}

    public Rider(String id, String name, int capacity) {
        this.id = id;
        this.name = name;
        this.capacity = Math.max(1, capacity);
        this.activeOrderCount = 0;
        this.status = RiderStatus.OFFLINE;
        this.createdAt = Instant.now();
    }

    public String getId() { return id; }
    public String getName() { return name; }
    public int getCapacity() { return capacity; }
    public int getActiveOrderCount() { return activeOrderCount; }
    public RiderStatus getStatus() { return status; }
    public Double getLastLat() { return lastLat; }
    public Double getLastLng() { return lastLng; }
    public Instant getLastSeenAt() { return lastSeenAt; }
    public Instant getCreatedAt() { return createdAt; }

    public void setStatus(RiderStatus status) { this.status = status; }
    public void setLastLocation(double lat, double lng, Instant seenAt) {
        this.lastLat = lat;
        this.lastLng = lng;
        this.lastSeenAt = seenAt;
        this.status = RiderStatus.ONLINE;
    }
    public boolean hasCapacity() {
        return activeOrderCount < capacity;
    }
}
