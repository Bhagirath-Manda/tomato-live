package com.tomato.live.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStateMachine;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.RestaurantRepository;
import com.tomato.live.domain.repositories.RiderRepository;
import com.tomato.live.location.LocationService;
import com.tomato.live.location.RiderLocation;
import com.tomato.live.realtime.TrackingEvent;
import com.tomato.live.realtime.TrackingPublisher;
import com.tomato.live.security.Role;
import com.tomato.live.security.UserPrincipal;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final DispatchService dispatchService;
    private final LocationService locationService;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public OrderService(OrderRepository orderRepository,
                        RestaurantRepository restaurantRepository,
                        RiderRepository riderRepository,
                        DispatchOfferRepository offerRepository,
                        DispatchService dispatchService,
                        LocationService locationService,
                        TrackingPublisher trackingPublisher,
                        ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.dispatchService = dispatchService;
        this.locationService = locationService;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public CreateOrderResult createOrder(UserPrincipal principal,
                                         String idempotencyKey,
                                         OrderDtos.CreateOrderRequest request) {
        if (!principal.isAdmin() && !principal.hasRole(Role.CUSTOMER)) {
            throw ApiException.forbidden("FORBIDDEN", "Only customers or admins can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String key = idempotencyKey.trim();
        if (key.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 128 characters");
        }

        String customerId = principal.actorId();
        Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key);
        if (existing.isPresent()) {
            return new CreateOrderResult(toResponse(existing.get()), false);
        }

        try {
            Order saved = transactionTemplate.execute(status -> persistNewOrder(customerId, key, request));
            return new CreateOrderResult(toResponse(saved), true);
        } catch (DataIntegrityViolationException race) {
            // Concurrent identical request won the unique constraint race — return that order idempotently
            Order winner = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key)
                    .orElseThrow(() -> race);
            return new CreateOrderResult(toResponse(winner), false);
        }
    }

    private Order persistNewOrder(String customerId, String idempotencyKey, OrderDtos.CreateOrderRequest request) {
        Restaurant restaurant = restaurantRepository.findById(request.restaurantId())
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found: " + request.restaurantId()));

        double deliveryLat;
        double deliveryLng;
        if (request.deliveryLocation() != null) {
            deliveryLat = request.deliveryLocation().lat();
            deliveryLng = request.deliveryLocation().lng();
        } else if (request.deliveryLat() != null && request.deliveryLng() != null) {
            deliveryLat = request.deliveryLat();
            deliveryLng = request.deliveryLng();
        } else {
            throw ApiException.badRequest("MISSING_DELIVERY_LOCATION",
                    "Provide delivery_location {lat, lng} or delivery_lat and delivery_lng");
        }
        GeoUtils.validateCoordinates(deliveryLat, deliveryLng);

        BigDecimal total = computeTotal(request);
        String itemsJson = serializeItems(request.items());

        Order order = new Order(
                UUID.randomUUID().toString(),
                customerId,
                restaurant.getId(),
                idempotencyKey,
                total,
                itemsJson,
                restaurant.getLat(),
                restaurant.getLng(),
                deliveryLat,
                deliveryLng
        );
        return orderRepository.saveAndFlush(order);
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(String orderId, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        assertCanViewOrder(order, principal);
        return toResponse(order);
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(String orderId,
                                                OrderDtos.UpdateOrderStatusRequest request,
                                                UserPrincipal principal) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        OrderStatus next;
        try {
            next = OrderStatus.fromString(request.status());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_STATUS",
                    "Status must be one of PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED");
        }

        assertCanTransition(order, next, principal);
        OrderStateMachine.validateTransition(order.getStatus(), next, order.getPaymentStatus());

        if (next == OrderStatus.PICKED_UP && order.getRiderId() == null && !principal.isAdmin()) {
            throw ApiException.conflict("NO_RIDER_ASSIGNED", "Order has no assigned rider yet");
        }

        order.applyTransition(next, request.reason());
        orderRepository.save(order);

        Instant now = Instant.now();
        if (next == OrderStatus.CANCELLED) {
            offerRepository.cancelAllPendingOffersForOrder(orderId, now);
        }
        if ((next == OrderStatus.DELIVERED || next == OrderStatus.CANCELLED) && order.getRiderId() != null) {
            riderRepository.releaseCapacitySlot(order.getRiderId());
        }

        OrderDtos.OrderResponse response = toResponse(order);

        // Publish async work strictly AFTER the DB transaction commits so workers see committed state
        Runnable postCommit = () -> {
            if (next == OrderStatus.READY && order.getRiderId() == null) {
                dispatchService.enqueueOrder(orderId, 1);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", response.status());
            data.put("eta_seconds", response.etaSeconds());
            data.put("eta_stage", response.etaStage());
            if (response.riderId() != null) {
                data.put("rider_id", response.riderId());
            }
            if (response.riderLocation() != null) {
                data.put("lat", response.riderLocation().lat());
                data.put("lng", response.riderLocation().lng());
            }
            if (response.cancellationReason() != null) {
                data.put("reason", response.cancellationReason());
            }
            trackingPublisher.publish(new TrackingEvent("status_update", orderId, response.status(), now, data));
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    postCommit.run();
                }
            });
        } else {
            postCommit.run();
        }

        return response;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribeTracking(String orderId, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        assertCanViewOrder(order, principal);

        OrderDtos.OrderResponse snapshot = toResponse(order);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", snapshot.id());
        data.put("status", snapshot.status());
        data.put("payment_status", snapshot.paymentStatus());
        data.put("eta_seconds", snapshot.etaSeconds());
        data.put("eta_stage", snapshot.etaStage());
        if (snapshot.riderId() != null) {
            data.put("rider_id", snapshot.riderId());
        }
        if (snapshot.riderLocation() != null) {
            data.put("lat", snapshot.riderLocation().lat());
            data.put("lng", snapshot.riderLocation().lng());
        }
        if (snapshot.delayReason() != null) {
            data.put("delay_reason", snapshot.delayReason());
        }
        TrackingEvent initial = new TrackingEvent("snapshot", orderId, snapshot.status(), Instant.now(), data);
        return trackingPublisher.subscribe(orderId, initial);
    }

    public OrderDtos.OrderResponse toResponse(Order order) {
        RiderLocation riderLoc = order.getRiderId() != null
                ? locationService.getRiderLocation(order.getRiderId()).orElse(null)
                : null;
        LocationService.EtaInfo eta = locationService.computeEta(order, riderLoc);
        return OrderDtos.OrderResponse.from(order, riderLoc, eta);
    }

    private void assertCanViewOrder(Order order, UserPrincipal principal) {
        if (principal.isAdmin()) {
            return;
        }
        boolean allowed = (principal.hasRole(Role.CUSTOMER) && order.getCustomerId().equals(principal.actorId()))
                || (principal.hasRole(Role.RESTAURANT) && order.getRestaurantId().equals(principal.actorId()))
                || (principal.hasRole(Role.RIDER) && principal.actorId().equals(order.getRiderId()));
        if (!allowed) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have access to this order");
        }
    }

    private void assertCanTransition(Order order, OrderStatus next, UserPrincipal principal) {
        if (principal.isAdmin()) {
            return;
        }
        switch (next) {
            case ACCEPTED, READY -> {
                if (!(principal.hasRole(Role.RESTAURANT) && order.getRestaurantId().equals(principal.actorId()))) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the restaurant or an admin can mark an order " + next);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (!(principal.hasRole(Role.RIDER) && principal.actorId().equals(order.getRiderId()))) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider or an admin can mark an order " + next);
                }
            }
            case CANCELLED -> {
                boolean isCustomer = principal.hasRole(Role.CUSTOMER) && order.getCustomerId().equals(principal.actorId());
                boolean isRestaurant = principal.hasRole(Role.RESTAURANT) && order.getRestaurantId().equals(principal.actorId());
                if (!isCustomer && !isRestaurant) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the customer, restaurant, or admin can cancel this order");
                }
            }
            default -> throw ApiException.conflict("INVALID_STATE_TRANSITION", "Cannot transition order to " + next);
        }
    }

    private BigDecimal computeTotal(OrderDtos.CreateOrderRequest request) {
        if (request.total() != null && request.total().compareTo(BigDecimal.ZERO) > 0) {
            return request.total().setScale(2, RoundingMode.HALF_UP);
        }
        if (request.items() != null && !request.items().isEmpty()) {
            BigDecimal sum = BigDecimal.ZERO;
            for (var item : request.items()) {
                sum = sum.add(item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())));
            }
            return sum.setScale(2, RoundingMode.HALF_UP);
        }
        throw ApiException.badRequest("INVALID_TOTAL", "Provide a positive total or non-empty items list");
    }

    private String serializeItems(Object items) {
        if (items == null) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(items);
        } catch (Exception e) {
            return "[]";
        }
    }

    public record CreateOrderResult(OrderDtos.OrderResponse order, boolean created) {}
}
