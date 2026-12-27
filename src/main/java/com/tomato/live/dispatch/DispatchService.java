package com.tomato.live.dispatch;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.LocationStore;
import com.tomato.live.location.NearbyRider;
import com.tomato.live.location.RiderLocation;
import com.tomato.live.realtime.TrackingEvent;
import com.tomato.live.realtime.TrackingPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationStore locationStore;
    private final LocationService locationService;
    private final DispatchQueue dispatchQueue;
    private final TrackingPublisher trackingPublisher;
    private final AppProperties properties;
    private final TransactionTemplate transactionTemplate;

    public DispatchService(OrderRepository orderRepository,
                           RiderRepository riderRepository,
                           DispatchOfferRepository offerRepository,
                           LocationStore locationStore,
                           LocationService locationService,
                           DispatchQueue dispatchQueue,
                           TrackingPublisher trackingPublisher,
                           AppProperties properties,
                           PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.locationService = locationService;
        this.dispatchQueue = dispatchQueue;
        this.trackingPublisher = trackingPublisher;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public void enqueueOrder(String orderId, int attempt) {
        dispatchQueue.enqueue(new DispatchTask(orderId, attempt, Instant.now()));
    }

    public void enqueueOrderDelayed(String orderId, int attempt, long delayMs) {
        dispatchQueue.enqueueDelayed(new DispatchTask(orderId, attempt, Instant.now()), delayMs);
    }

    /**
     * Core async dispatch step executed by worker threads (never inside the HTTP request).
     * Creates at most one live PENDING offer per READY unassigned order.
     */
    @Transactional
    public Optional<DispatchOffer> attemptDispatch(String orderId, int attempt) {
        Optional<Order> maybeOrder = orderRepository.findByIdForUpdate(orderId);
        if (maybeOrder.isEmpty()) {
            return Optional.empty();
        }
        Order order = maybeOrder.get();
        if (order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }

        Instant now = Instant.now();
        if (offerRepository.existsByOrderIdAndStatusAndExpiresAtAfter(orderId, OfferStatus.PENDING, now)) {
            return Optional.empty();
        }

        Set<String> alreadyOffered = new HashSet<>(offerRepository.findOfferedRiderIdsByOrderId(orderId));
        Optional<NearbyRider> chosen = selectBestCandidate(order, alreadyOffered, now);

        if (chosen.isEmpty()) {
            order.setDelayReason("NO_RIDER_AVAILABLE");
            order.incrementDispatchAttempts();
            orderRepository.save(order);
            enqueueOrderDelayed(orderId, attempt + 1, properties.dispatch().retryDelayMs());
            log.debug("No available rider for order {} (attempt {}), re-enqueued", orderId, attempt);
            return Optional.empty();
        }

        NearbyRider candidate = chosen.get();
        Instant expiresAt = now.plusSeconds(properties.dispatch().offerTimeoutSeconds());
        DispatchOffer offer = new DispatchOffer(
                UUID.randomUUID().toString(),
                orderId,
                candidate.riderId(),
                candidate.distanceKm(),
                expiresAt
        );
        offerRepository.save(offer);
        order.incrementDispatchAttempts();
        order.setDelayReason(attempt > 1 ? "OFFER_TIMEOUT_RETRY" : null);
        orderRepository.save(order);

        log.info("Offered order {} to rider {} (distance={}km, expires={})",
                orderId, candidate.riderId(), Math.round(candidate.distanceKm() * 100.0) / 100.0, expiresAt);
        return Optional.of(offer);
    }

    private Optional<NearbyRider> selectBestCandidate(Order order, Set<String> alreadyOffered, Instant now) {
        double initialRadius = properties.dispatch().initialRadiusKm();
        double maxRadius = properties.dispatch().maxRadiusKm();
        int maxCandidates = properties.dispatch().maxCandidates();
        Instant activeSince = locationService.activeSinceCutoff();

        double[] radii = (initialRadius < maxRadius)
                ? new double[]{initialRadius, Math.min(maxRadius, initialRadius * 2.0), maxRadius}
                : new double[]{maxRadius};

        for (double radius : radii) {
            List<NearbyRider> nearby = locationStore.findNearestRiders(
                    order.getPickupLat(), order.getPickupLng(), radius, maxCandidates, activeSince);
            if (nearby.isEmpty()) {
                continue;
            }

            List<String> candidateIds = nearby.stream()
                    .map(NearbyRider::riderId)
                    .filter(id -> !alreadyOffered.contains(id))
                    .toList();
            if (candidateIds.isEmpty()) {
                continue;
            }

            Map<String, Rider> riderMap = new LinkedHashMap<>();
            for (Rider r : riderRepository.findAllByIdIn(candidateIds)) {
                riderMap.put(r.getId(), r);
            }

            // Pick the closest rider with spare capacity; prefer riders without another pending offer first
            record ScoredCandidate(NearbyRider nearby, long pendingOffers) {}
            Optional<ScoredCandidate> best = nearby.stream()
                    .filter(n -> !alreadyOffered.contains(n.riderId()))
                    .filter(n -> {
                        Rider r = riderMap.get(n.riderId());
                        return r != null && r.hasCapacity();
                    })
                    .map(n -> new ScoredCandidate(
                            n, offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(n.riderId(), OfferStatus.PENDING, now)))
                    .min(Comparator.comparingLong(ScoredCandidate::pendingOffers)
                            .thenComparingDouble(sc -> sc.nearby().distanceKm()));

            if (best.isPresent()) {
                return Optional.of(best.get().nearby());
            }
        }
        return Optional.empty();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> getPendingOffersForRider(String riderId) {
        Instant now = Instant.now();
        List<DispatchOffer> offers = offerRepository
                .findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(riderId, OfferStatus.PENDING, now);
        return offers.stream().map(offer -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", offer.getId());
            item.put("order_id", offer.getOrderId());
            item.put("status", offer.getStatus().name());
            item.put("distance_km", Math.round(offer.getDistanceKm() * 100.0) / 100.0);
            item.put("expires_at", offer.getExpiresAt());
            orderRepository.findById(offer.getOrderId()).ifPresent(o -> {
                item.put("pickup_lat", o.getPickupLat());
                item.put("pickup_lng", o.getPickupLng());
                item.put("delivery_lat", o.getDeliveryLat());
                item.put("delivery_lng", o.getDeliveryLng());
            });
            return item;
        }).toList();
    }

    /**
     * Concurrency-safe offer acceptance.
     * Guarantees:
     * 1. Zero double assignment (Order row lock + atomic WHERE rider_id IS NULL)
     * 2. Zero over-capacity (atomic WHERE active_order_count < capacity)
     * 3. Late accepts after 30s timeout are deterministically rejected with 409 OFFER_EXPIRED
     * 4. Uses a single transaction per attempt (no REQUIRES_NEW) so row locks can never self-deadlock.
     */
    public Map<String, Object> acceptOffer(String riderId, String offerId) {
        record AcceptOutcome(
                Map<String, Object> successBody,
                ApiException error,
                String reEnqueueOrderId,
                TrackingEvent trackingEvent
        ) {}

        AcceptOutcome outcome = transactionTemplate.execute(txStatus -> {
            DispatchOffer lookup = offerRepository.findById(offerId).orElse(null);
            if (lookup == null) {
                return new AcceptOutcome(null, ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId), null, null);
            }
            if (!lookup.getRiderId().equals(riderId)) {
                return new AcceptOutcome(null, ApiException.forbidden("FORBIDDEN", "This offer does not belong to rider " + riderId), null, null);
            }

            // Consistent lock ordering: Order FIRST, then Offer, to prevent deadlocks under parallel accepts
            Order order = orderRepository.findByIdForUpdate(lookup.getOrderId()).orElse(null);
            if (order == null) {
                return new AcceptOutcome(null, ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + lookup.getOrderId()), null, null);
            }
            DispatchOffer offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
            if (offer == null) {
                return new AcceptOutcome(null, ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId), null, null);
            }

            Instant now = Instant.now();

            if (offer.getStatus() == OfferStatus.EXPIRED) {
                return new AcceptOutcome(null, ApiException.conflict("OFFER_EXPIRED", "Offer has expired"), null, null);
            }
            if (offer.getStatus() == OfferStatus.ACCEPTED) {
                return new AcceptOutcome(null, ApiException.conflict("OFFER_ALREADY_ACCEPTED", "Offer was already accepted"), null, null);
            }
            if (offer.getStatus() != OfferStatus.PENDING) {
                return new AcceptOutcome(null, ApiException.conflict("OFFER_NOT_ACTIVE", "Offer is no longer active (status: " + offer.getStatus() + ")"), null, null);
            }

            // Enforce strict timeout even if the background sweeper hasn't ticked yet (commit EXPIRED cleanly!)
            if (offer.isExpiredAt(now)) {
                offer.setStatus(OfferStatus.EXPIRED);
                offerRepository.save(offer);
                String reEnqueue = (order.getStatus() == OrderStatus.READY && order.getRiderId() == null)
                        ? order.getId() : null;
                return new AcceptOutcome(null, ApiException.conflict("OFFER_EXPIRED", "Offer expired before acceptance"), reEnqueue, null);
            }

            if (order.getStatus() != OrderStatus.READY) {
                offer.setStatus(OfferStatus.CANCELLED);
                offerRepository.save(offer);
                return new AcceptOutcome(null, ApiException.conflict("ORDER_NOT_READY", "Order is no longer READY (status: " + order.getStatus() + ")"), null, null);
            }
            if (order.getRiderId() != null) {
                offer.setStatus(OfferStatus.CANCELLED);
                offerRepository.save(offer);
                return new AcceptOutcome(null, ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order has already been assigned to another rider"), null, null);
            }

            // Atomic capacity check-and-increment in the database
            int reserved = riderRepository.tryReserveCapacitySlot(riderId);
            if (reserved == 0) {
                return new AcceptOutcome(null, ApiException.conflict("RIDER_AT_CAPACITY", "Rider has reached maximum concurrent order capacity"), null, null);
            }

            // Atomic single-winner order claim in the database
            int assigned = orderRepository.tryAssignRider(order.getId(), riderId, now);
            if (assigned == 0) {
                txStatus.setRollbackOnly();
                return new AcceptOutcome(null, ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order has already been assigned to another rider"), null, null);
            }

            offer.setStatus(OfferStatus.ACCEPTED);
            offerRepository.save(offer);
            offerRepository.cancelOtherPendingOffers(order.getId(), offerId, now);

            RiderLocation riderLoc = locationService.getRiderLocation(riderId).orElse(null);
            LocationService.EtaInfo eta = locationService.computeEta(order, riderLoc);

            Map<String, Object> eventData = new LinkedHashMap<>();
            eventData.put("rider_id", riderId);
            eventData.put("offer_id", offerId);
            eventData.put("eta_seconds", eta.etaSeconds());
            eventData.put("eta_stage", eta.stage());
            if (riderLoc != null) {
                eventData.put("lat", riderLoc.lat());
                eventData.put("lng", riderLoc.lng());
            }
            TrackingEvent event = new TrackingEvent(
                    "rider_assigned",
                    order.getId(),
                    order.getStatus().name(),
                    now,
                    eventData
            );

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("offer_id", offerId);
            response.put("order_id", order.getId());
            response.put("rider_id", riderId);
            response.put("status", "ACCEPTED");
            response.put("order_status", OrderStatus.READY.name());
            response.put("eta_seconds", eta.etaSeconds());
            response.put("assigned_at", now);
            return new AcceptOutcome(response, null, null, event);
        });

        // Perform side effects strictly AFTER commit (locks released!)
        if (outcome.reEnqueueOrderId() != null) {
            enqueueOrder(outcome.reEnqueueOrderId(), 2);
        }
        if (outcome.trackingEvent() != null) {
            trackingPublisher.publish(outcome.trackingEvent());
        }
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.successBody();
    }

    @Transactional
    public Map<String, Object> rejectOffer(String riderId, String offerId) {
        DispatchOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));
        if (!offer.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to rider " + riderId);
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw ApiException.conflict("OFFER_NOT_ACTIVE", "Offer is no longer active (status: " + offer.getStatus() + ")");
        }
        offer.setStatus(OfferStatus.REJECTED);
        offerRepository.save(offer);
        enqueueOrder(offer.getOrderId(), 2);

        return Map.of(
                "offer_id", offerId,
                "order_id", offer.getOrderId(),
                "status", OfferStatus.REJECTED.name()
        );
    }
}
