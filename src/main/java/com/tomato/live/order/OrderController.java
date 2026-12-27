package com.tomato.live.order;

import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order lifecycle, state machine transitions, and live SSE tracking")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order idempotently using the Idempotency-Key header")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        OrderService.CreateOrderResult result = orderService.createOrder(principal, idempotencyKey, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details including live rider location and ETA")
    public ResponseEntity<OrderDtos.OrderResponse> getOrder(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return ResponseEntity.ok(orderService.getOrder(id, principal));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order state (triggers async dispatch when transitioning to READY)")
    public ResponseEntity<OrderDtos.OrderResponse> updateStatus(
            @PathVariable String id,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return ResponseEntity.ok(orderService.updateStatus(id, request, principal));
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to real-time SSE tracking events (status, rider location, ETA)")
    public SseEmitter trackOrder(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return orderService.subscribeTracking(id, principal);
    }
}
