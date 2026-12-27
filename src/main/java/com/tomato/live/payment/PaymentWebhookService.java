package com.tomato.live.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.PaymentEvent;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.domain.repositories.PaymentEventRepository;
import com.tomato.live.realtime.TrackingEvent;
import com.tomato.live.realtime.TrackingPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class PaymentWebhookService {

    private final PaymentWebhookVerifier verifier;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final TrackingPublisher trackingPublisher;
    private final ObjectMapper objectMapper;

    public PaymentWebhookService(PaymentWebhookVerifier verifier,
                                 PaymentEventRepository paymentEventRepository,
                                 OrderRepository orderRepository,
                                 TrackingPublisher trackingPublisher,
                                 ObjectMapper objectMapper) {
        this.verifier = verifier;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.trackingPublisher = trackingPublisher;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Map<String, Object> handleWebhook(String signatureHeader, byte[] rawBody) {
        verifier.verifyAndExtractTimestamp(signatureHeader, rawBody);

        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception e) {
            throw ApiException.badRequest("INVALID_JSON", "Webhook body must be valid JSON");
        }

        String eventId = textOrNull(root, "id");
        String eventType = textOrNull(root, "type");
        JsonNode data = root.path("data");
        String orderId = textOrNull(data, "order_id");

        if (eventId == null || eventType == null || orderId == null) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                    "Webhook payload must include id, type, and data.order_id");
        }

        // Idempotency check: duplicate event IDs are safely ignored without re-applying state changes
        if (paymentEventRepository.existsById(eventId)) {
            return Map.of(
                    "status", "already_processed",
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        BigDecimal amount = null;
        if (data.has("amount") && !data.get("amount").isNull()) {
            amount = data.get("amount").decimalValue();
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        String payloadHash = PaymentWebhookVerifier.sha256Hex(rawBody);
        try {
            paymentEventRepository.saveAndFlush(new PaymentEvent(eventId, orderId, eventType, amount, payloadHash));
        } catch (DataIntegrityViolationException duplicate) {
            return Map.of(
                    "status", "already_processed",
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        if ("payment.succeeded".equals(eventType)) {
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            order.setPaymentRef(eventId);
            orderRepository.save(order);
        } else if ("payment.failed".equals(eventType)) {
            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                order.setPaymentStatus(PaymentStatus.FAILED);
                order.setPaymentRef(eventId);
                orderRepository.save(order);
            }
        }

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("payment_status", order.getPaymentStatus().name());
        eventData.put("event_type", eventType);
        eventData.put("event_id", eventId);
        trackingPublisher.publish(new TrackingEvent(
                "payment_update",
                orderId,
                order.getStatus().name(),
                Instant.now(),
                eventData
        ));

        return Map.of(
                "status", "processed",
                "event_id", eventId,
                "order_id", orderId,
                "payment_status", order.getPaymentStatus().name()
        );
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String value = node.get(field).asText();
        return value == null || value.isBlank() ? null : value.trim();
    }
}
