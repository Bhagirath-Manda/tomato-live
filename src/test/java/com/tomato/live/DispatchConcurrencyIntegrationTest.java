package com.tomato.live;

import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.dispatch.OfferTimeoutSweeper;
import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.RestaurantRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G1: Integration tests verifying dispatch concurrency invariants:
 * 1. Never two riders assigned to the same order
 * 2. Never more active orders than a rider's capacity
 * 3. Late accept after offer timeout is rejected and order moves to next rider
 */
@SpringBootTest
@ActiveProfiles("test")
class DispatchConcurrencyIntegrationTest {

    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DispatchOfferRepository offerRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private OfferTimeoutSweeper timeoutSweeper;
    @Autowired private LocationService locationService;

    @Test
    void preventsDoubleAssignmentWhenMultipleRidersAcceptConcurrently() throws Exception {
        Restaurant rest = restaurantRepository.save(new Restaurant(UUID.randomUUID().toString(), "Race Kitchen", 12.9716, 77.5946));
        Order order = createReadyOrder(rest);

        int contenders = 12;
        List<DispatchOffer> offers = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            Rider rider = riderRepository.save(new Rider(UUID.randomUUID().toString(), "r-" + i, 2));
            DispatchOffer offer = offerRepository.save(new DispatchOffer(
                    UUID.randomUUID().toString(),
                    order.getId(),
                    rider.getId(),
                    0.5 + i * 0.1,
                    Instant.now().plusSeconds(30)
            ));
            offers.add(offer);
        }

        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        CountDownLatch ready = new CountDownLatch(contenders);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (DispatchOffer offer : offers) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    dispatchService.acceptOffer(offer.getRiderId(), offer.getId());
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus().value() == 409) {
                        conflicts.incrementAndGet();
                    } else {
                        throw ex;
                    }
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdownNow();

        assertEquals(1, successes.get(), "Exactly ONE rider must win the order");
        assertEquals(contenders - 1, conflicts.get(), "All other contenders must receive 409 Conflict");

        Order reloaded = orderRepository.findById(order.getId()).orElseThrow();
        assertNotNull(reloaded.getRiderId());
        long acceptedOffers = offerRepository.findByOrderId(order.getId()).stream()
                .filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();
        assertEquals(1L, acceptedOffers);
    }

    @Test
    void enforcesRiderCapacityUnderConcurrentAccepts() throws Exception {
        Restaurant rest = restaurantRepository.save(new Restaurant(UUID.randomUUID().toString(), "Cap Kitchen", 12.9716, 77.5946));
        int capacity = 2;
        Rider rider = riderRepository.save(new Rider(UUID.randomUUID().toString(), "cap-rider", capacity));

        int numOrders = 8;
        List<DispatchOffer> offers = new ArrayList<>();
        for (int i = 0; i < numOrders; i++) {
            Order order = createReadyOrder(rest);
            DispatchOffer offer = offerRepository.save(new DispatchOffer(
                    UUID.randomUUID().toString(),
                    order.getId(),
                    rider.getId(),
                    0.5,
                    Instant.now().plusSeconds(30)
            ));
            offers.add(offer);
        }

        ExecutorService pool = Executors.newFixedThreadPool(numOrders);
        CountDownLatch ready = new CountDownLatch(numOrders);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger capacityRejections = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (DispatchOffer offer : offers) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    dispatchService.acceptOffer(rider.getId(), offer.getId());
                    successes.incrementAndGet();
                } catch (ApiException ex) {
                    if ("RIDER_AT_CAPACITY".equals(ex.getCode())) {
                        capacityRejections.incrementAndGet();
                    } else {
                        throw ex;
                    }
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdownNow();

        assertEquals(capacity, successes.get(), "Rider must never exceed capacity");
        assertEquals(numOrders - capacity, capacityRejections.get());
        Rider reloaded = riderRepository.findById(rider.getId()).orElseThrow();
        assertEquals(capacity, reloaded.getActiveOrderCount());
    }

    @Test
    void rejectsLateAcceptAfterTimeoutAndOffersNextNearestRider() throws Exception {
        double lat = 12.9100;
        double lng = 77.6100;
        Restaurant rest = restaurantRepository.save(new Restaurant(UUID.randomUUID().toString(), "Timeout Kitchen", lat, lng));

        Rider r1 = riderRepository.save(new Rider(UUID.randomUUID().toString(), "nearest-rider", 2));
        Rider r2 = riderRepository.save(new Rider(UUID.randomUUID().toString(), "second-rider", 2));
        locationService.seedRiderOnline(r1.getId(), lat + 0.001, lng, Instant.now());
        locationService.seedRiderOnline(r2.getId(), lat + 0.005, lng, Instant.now());

        Order order = createReadyOrder(rest);

        // Offer expired 1 second ago to nearest rider r1
        DispatchOffer expiredOffer = offerRepository.save(new DispatchOffer(
                UUID.randomUUID().toString(),
                order.getId(),
                r1.getId(),
                0.11,
                Instant.now().minusSeconds(1)
        ));

        // Even before sweeper runs, accepting expired offer must fail with 409 OFFER_EXPIRED
        ApiException ex = assertThrows(ApiException.class,
                () -> dispatchService.acceptOffer(r1.getId(), expiredOffer.getId()));
        assertEquals("OFFER_EXPIRED", ex.getCode());

        DispatchOffer reloadedExpired = offerRepository.findById(expiredOffer.getId()).orElseThrow();
        assertEquals(OfferStatus.EXPIRED, reloadedExpired.getStatus());

        // Async dispatch worker automatically re-offers the order to r2 (never re-offering expired r1)
        DispatchOffer nextOffer = null;
        for (int attempt = 0; attempt < 25; attempt++) {
            nextOffer = offerRepository.findByOrderId(order.getId()).stream()
                    .filter(o -> o.getStatus() == OfferStatus.PENDING)
                    .findFirst()
                    .orElse(null);
            if (nextOffer != null) {
                break;
            }
            Thread.sleep(50);
        }
        assertNotNull(nextOffer, "Async dispatch worker must offer order to next nearest rider after timeout");
        assertNotEquals(r1.getId(), nextOffer.getRiderId());
        assertEquals(r2.getId(), nextOffer.getRiderId());
        assertTrue(nextOffer.getExpiresAt().isAfter(Instant.now()));
    }

    private Order createReadyOrder(Restaurant rest) {
        Order order = new Order(
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                rest.getId(),
                "idem-" + UUID.randomUUID(),
                BigDecimal.valueOf(300.00),
                "[]",
                rest.getLat(),
                rest.getLng(),
                rest.getLat() + 0.01,
                rest.getLng() + 0.01
        );
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.applyTransition(OrderStatus.ACCEPTED, null);
        order.applyTransition(OrderStatus.READY, null);
        return orderRepository.saveAndFlush(order);
    }
}
