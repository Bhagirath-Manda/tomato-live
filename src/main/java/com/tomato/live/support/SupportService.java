package com.tomato.live.support;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.repositories.OrderRepository;
import com.tomato.live.security.Role;
import com.tomato.live.security.UserPrincipal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SupportService {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final OrderRepository orderRepository;
    private final OrderSupportTools tools;
    private final LlmSupportClient llmClient;

    public SupportService(OrderRepository orderRepository,
                          OrderSupportTools tools,
                          LlmSupportClient llmClient) {
        this.orderRepository = orderRepository;
        this.tools = tools;
        this.llmClient = llmClient;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> ask(String requestedOrderId, String question, UserPrincipal principal) {
        String orderId = resolveOrderId(requestedOrderId, question);
        if (orderId == null || orderId.isBlank()) {
            throw ApiException.badRequest("ORDER_ID_REQUIRED", "Provide order_id or include the order UUID in your question");
        }

        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (!principal.isAdmin()
                && !(principal.hasRole(Role.CUSTOMER) && order.getCustomerId().equals(principal.actorId()))
                && !(principal.hasRole(Role.RESTAURANT) && order.getRestaurantId().equals(principal.actorId()))
                && !(principal.hasRole(Role.RIDER) && principal.actorId().equals(order.getRiderId()))) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to ask about this order");
        }

        // Execute strictly read-only real DB tool calls
        Map<String, Object> statusResult = tools.getOrderStatus(orderId);
        Map<String, Object> trackingResult = tools.getDeliveryTracking(orderId);
        DelayClassification delay = tools.classifyDelayReason(orderId);

        List<Map<String, Object>> toolCalls = new ArrayList<>();
        toolCalls.add(Map.of("tool", "get_order_status", "arguments", Map.of("order_id", orderId), "result", statusResult));
        toolCalls.add(Map.of("tool", "get_delivery_tracking", "arguments", Map.of("order_id", orderId), "result", trackingResult));
        toolCalls.add(Map.of("tool", "classify_delay_reason", "arguments", Map.of("order_id", orderId), "result", Map.of(
                "reason", delay.reason(),
                "severity", delay.severity(),
                "explanation", delay.explanation(),
                "elapsed_seconds", delay.elapsedSeconds()
        )));

        String actualStatus = String.valueOf(statusResult.get("status"));
        long etaSeconds = ((Number) trackingResult.getOrDefault("eta_seconds", 0L)).longValue();

        String mode = "deterministic";
        String answer;
        if (llmClient.isConfigured()) {
            Map<String, Object> allFacts = Map.of(
                    "order_status", statusResult,
                    "delivery_tracking", trackingResult,
                    "delay_classification", Map.of(
                            "reason", delay.reason(),
                            "severity", delay.severity(),
                            "explanation", delay.explanation()
                    )
            );
            Optional<String> llmAnswer = llmClient.synthesizeAnswer(question, allFacts, actualStatus);
            if (llmAnswer.isPresent()) {
                answer = llmAnswer.get();
                mode = "llm";
            } else {
                answer = buildDeterministicAnswer(question, statusResult, trackingResult, delay);
            }
        } else {
            answer = buildDeterministicAnswer(question, statusResult, trackingResult, delay);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("order_id", orderId);
        response.put("order_status", actualStatus);
        response.put("payment_status", statusResult.get("payment_status"));
        response.put("eta_seconds", etaSeconds);
        response.put("delay_reason", delay.reason());
        response.put("delay_severity", delay.severity());
        response.put("answer", answer);
        response.put("grounded", true);
        response.put("mode", mode);
        response.put("tool_calls", toolCalls);
        return response;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> opsDelaySummary() {
        List<Order> active = orderRepository.findByStatusIn(List.of(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP));
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Map<String, Object>> delayedOrders = new ArrayList<>();

        for (Order order : active) {
            DelayClassification c = tools.classifyDelayReason(order.getId());
            counts.merge(c.reason(), 1, Integer::sum);
            if (!"ON_TIME".equals(c.reason()) && !"PREPARING_ON_TIME".equals(c.reason())) {
                delayedOrders.add(Map.of(
                        "order_id", order.getId(),
                        "status", order.getStatus().name(),
                        "delay_reason", c.reason(),
                        "severity", c.severity(),
                        "elapsed_seconds", c.elapsedSeconds(),
                        "explanation", c.explanation()
                ));
            }
        }

        return Map.of(
                "active_orders", active.size(),
                "reason_counts", counts,
                "attention_required", delayedOrders
        );
    }

    private String buildDeterministicAnswer(String question,
                                            Map<String, Object> statusResult,
                                            Map<String, Object> trackingResult,
                                            DelayClassification delay) {
        String orderId = String.valueOf(statusResult.get("order_id"));
        String status = String.valueOf(statusResult.get("status"));
        String paymentStatus = String.valueOf(statusResult.get("payment_status"));
        long etaSeconds = ((Number) trackingResult.getOrDefault("eta_seconds", 0L)).longValue();
        long etaMinutes = Math.max(1L, Math.round(etaSeconds / 60.0));
        Object riderId = statusResult.get("rider_id");
        String q = question == null ? "" : question.toLowerCase();
        boolean askingWhyLate = q.contains("late") || q.contains("delay") || q.contains("why") || q.contains("taking long");

        if ("DELIVERED".equals(status)) {
            return "Order " + orderId + " has status DELIVERED. " + delay.explanation();
        }
        if ("CANCELLED".equals(status)) {
            return "Order " + orderId + " has status CANCELLED. " + delay.explanation();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(orderId).append(" is currently ").append(status);
        if (riderId != null) {
            sb.append(" (rider ").append(riderId).append(" assigned)");
        }
        sb.append(". Payment status is ").append(paymentStatus).append(".");

        if (etaSeconds > 0) {
            sb.append(" Current ETA is approximately ").append(etaMinutes).append(" minute(s) (")
                    .append(etaSeconds).append("s, stage: ").append(trackingResult.get("eta_stage")).append(").");
        }

        if (askingWhyLate || !"NONE".equals(delay.severity())) {
            sb.append(" Delay classification: ").append(delay.reason()).append(" — ").append(delay.explanation());
        }
        return sb.toString();
    }

    private String resolveOrderId(String explicitOrderId, String question) {
        if (explicitOrderId != null && !explicitOrderId.isBlank()) {
            return explicitOrderId.trim();
        }
        if (question != null) {
            Matcher matcher = UUID_PATTERN.matcher(question);
            if (matcher.find()) {
                return matcher.group();
            }
        }
        return null;
    }
}
