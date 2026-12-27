package com.tomato.live.location;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.RiderStatus;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.realtime.TrackingEvent;
import com.tomato.live.realtime.TrackingPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class LocationService {

    private static final Logger log = LoggerFactory.getLogger(LocationService.class);
    private static final long DB_SNAPSHOT_THROTTLE_MS = 15_000L;

    private final LocationStore locationStore;
    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final TrackingPublisher trackingPublisher;
    private final AppProperties properties;
    private final ConcurrentHashMap<String, Long> lastDbSnapshotMs = new ConcurrentHashMap<>();

    public LocationService(LocationStore locationStore,
                           RiderRepository riderRepository,
                           OrderRepository orderRepository,
                           TrackingPublisher trackingPublisher,
                           AppProperties properties) {
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.trackingPublisher = trackingPublisher;
        this.properties = properties;
    }

    public LocationDtos.LocationPingResponse recordPing(String riderId, LocationDtos.LocationPingRequest request) {
        GeoUtils.validateCoordinates(request.lat(), request.lng());

        if (!riderRepository.existsById(riderId)) {
            throw ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId);
        }

        Instant now = Instant.now();
        RiderLocation location = new RiderLocation(
                riderId, request.lat(), request.lng(), request.heading(), request.speedMps(), now
        );

        // Hot-path O(1)/O(log N) write to GEO store (never blocks on heavy DB transactions)
        locationStore.updateLocation(location);

        // Throttle DB snapshot writes to keep high-frequency 5s pings cheap at city scale
        long nowMs = now.toEpochMilli();
        Long lastSync = lastDbSnapshotMs.get(riderId);
        if (lastSync == null || (nowMs - lastSync) >= DB_SNAPSHOT_THROTTLE_MS) {
            lastDbSnapshotMs.put(riderId, nowMs);
            persistSnapshot(riderId, request.lat(), request.lng(), now);
        }

        // Broadcast live location + recomputed ETA to all active orders assigned to this rider
        List<Order> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        for (Order order : activeOrders) {
            EtaInfo eta = computeEta(order, location);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("rider_id", riderId);
            data.put("lat", location.lat());
            data.put("lng", location.lng());
            if (location.heading() != null) {
                data.put("heading", location.heading());
            }
            if (location.speedMps() != null) {
                data.put("speed_mps", location.speedMps());
            }
            data.put("distance_km", round2(eta.distanceKm()));
            data.put("eta_seconds", eta.etaSeconds());
            data.put("eta_stage", eta.stage());

            trackingPublisher.publish(new TrackingEvent(
                    "location_update",
                    order.getId(),
                    order.getStatus().name(),
                    now,
                    data
            ));
        }

        return new LocationDtos.LocationPingResponse(
                riderId,
                RiderStatus.ONLINE.name(),
                location.lat(),
                location.lng(),
                now,
                activeOrders.size()
        );
    }

    @Transactional
    public void persistSnapshot(String riderId, double lat, double lng, Instant now) {
        riderRepository.updateLocationSnapshot(riderId, RiderStatus.ONLINE, lat, lng, now);
    }

    public void seedRiderOnline(String riderId, double lat, double lng, Instant now) {
        RiderLocation loc = new RiderLocation(riderId, lat, lng, 0.0, 0.0, now);
        locationStore.updateLocation(loc);
        lastDbSnapshotMs.put(riderId, now.toEpochMilli());
    }

    public Optional<RiderLocation> getRiderLocation(String riderId) {
        return locationStore.getLocation(riderId);
    }

    public Instant activeSinceCutoff() {
        return Instant.now().minusSeconds(properties.location().offlineThresholdSeconds());
    }

    public EtaInfo computeEta(Order order, RiderLocation riderLocation) {
        double avgSpeed = properties.location().averageSpeedKmh();
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return new EtaInfo(0.0, 0L, order.getStatus().name());
        }

        double speedKmh = (riderLocation != null && riderLocation.speedMps() != null && riderLocation.speedMps() >= 1.5)
                ? Math.min(60.0, riderLocation.speedMps() * 3.6)
                : avgSpeed;

        if (order.getStatus() == OrderStatus.PICKED_UP) {
            double lat = riderLocation != null ? riderLocation.lat() : order.getPickupLat();
            double lng = riderLocation != null ? riderLocation.lng() : order.getPickupLng();
            double distKm = GeoUtils.haversineKm(lat, lng, order.getDeliveryLat(), order.getDeliveryLng());
            long travelSec = GeoUtils.estimateTravelSeconds(distKm, speedKmh);
            return new EtaInfo(distKm, travelSec, "EN_ROUTE_TO_CUSTOMER");
        }

        if (order.getStatus() == OrderStatus.READY && riderLocation != null) {
            double toPickupKm = GeoUtils.haversineKm(
                    riderLocation.lat(), riderLocation.lng(), order.getPickupLat(), order.getPickupLng());
            double pickupToDropKm = GeoUtils.haversineKm(
                    order.getPickupLat(), order.getPickupLng(), order.getDeliveryLat(), order.getDeliveryLng());
            long totalSec = GeoUtils.estimateTravelSeconds(toPickupKm, speedKmh)
                    + GeoUtils.estimateTravelSeconds(pickupToDropKm, avgSpeed)
                    + 60L; // pickup handoff buffer
            return new EtaInfo(toPickupKm + pickupToDropKm, totalSec, "EN_ROUTE_TO_RESTAURANT");
        }

        // Order not yet picked up and no rider location yet
        double deliveryKm = GeoUtils.haversineKm(
                order.getPickupLat(), order.getPickupLng(), order.getDeliveryLat(), order.getDeliveryLng());
        long prepBuffer = switch (order.getStatus()) {
            case PLACED -> properties.location().prepBufferSeconds() + 300L;
            case ACCEPTED -> properties.location().prepBufferSeconds() + 180L;
            case READY -> 120L;
            default -> 0L;
        };
        return new EtaInfo(deliveryKm, prepBuffer + GeoUtils.estimateTravelSeconds(deliveryKm, avgSpeed), "ESTIMATED");
    }

    @Scheduled(fixedDelayString = "${app.location.reaper-interval-ms:5000}")
    @Transactional
    public void reapSilentRiders() {
        Instant cutoff = activeSinceCutoff();
        List<String> evicted = locationStore.evictSilentRiders(cutoff);
        if (!evicted.isEmpty()) {
            evicted.forEach(lastDbSnapshotMs::remove);
            int updated = riderRepository.markOfflineByIds(evicted);
            log.info("Marked {} silent rider(s) OFFLINE (threshold={}s)",
                    updated, properties.location().offlineThresholdSeconds());
        }
    }

    public long onlineRiderCount() {
        return locationStore.activeRiderCount(activeSinceCutoff());
    }

    public String storeBackendName() {
        return locationStore.backendName();
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public record EtaInfo(double distanceKm, long etaSeconds, String stage) {}
}
