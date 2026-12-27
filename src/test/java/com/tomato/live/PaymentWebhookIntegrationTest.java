package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.payment.PaymentWebhookVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentWebhookIntegrationTest {

    private static final String SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void rejectsForgedAndReplayedWebhooksAndProcessesValidIdempotently() throws Exception {
        JsonNode actors = provisionActors();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        String orderId = createOrder(customerToken, restaurantId, "pay-idem-key-1");

        // Attempt to accept order BEFORE payment succeeds -> rejected with 409 PAYMENT_REQUIRED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        byte[] rawBody = objectMapper.writeValueAsBytes(Map.of(
                "id", "evt_test_" + orderId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 250.0)
        ));

        long now = Instant.now().getEpochSecond();

        // 1. Missing signature -> 401
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("MISSING_SIGNATURE"));

        // 2. Forged signature (wrong secret) -> 401
        String forgedSig = "t=" + now + ",v1=" + PaymentWebhookVerifier.computeSignatureHex("wrong_secret", now, rawBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", forgedSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // 3. Replayed stale timestamp (>300s old) -> 401
        long stale = now - 600;
        String staleSig = "t=" + stale + ",v1=" + PaymentWebhookVerifier.computeSignatureHex(SECRET, stale, rawBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("SIGNATURE_TIMESTAMP_EXPIRED"));

        // 4. Valid signed webhook -> 200 processed
        String validSig = "t=" + now + ",v1=" + PaymentWebhookVerifier.computeSignatureHex(SECRET, now, rawBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));

        // 5. Duplicate valid event ID -> idempotent 200 already_processed
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("already_processed"));

        // Now restaurant CAN accept the order
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Verify raw body tampering fails HMAC check even with same JSON keys/different spacing
        String tampered = new String(rawBody, StandardCharsets.UTF_8) + " ";
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tampered.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));
    }

    @Test
    void orderCreationIsIdempotentByHeader() throws Exception {
        JsonNode actors = provisionActors();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        String body = """
                {
                  "restaurant_id": "%s",
                  "items": [{"name": "Paneer Roll", "quantity": 2, "unit_price": 125.0}],
                  "delivery_location": {"lat": 12.975, "lng": 77.600}
                }
                """.formatted(restaurantId);

        MvcResult first = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "same-key-xyz")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.total").value(250.0))
                .andReturn();
        String firstId = objectMapper.readTree(first.getResponse().getContentAsString()).path("id").asText();

        MvcResult second = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "same-key-xyz")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        String secondId = objectMapper.readTree(second.getResponse().getContentAsString()).path("id").asText();

        org.junit.jupiter.api.Assertions.assertEquals(firstId, secondId);

        mockMvc.perform(get("/api/orders/" + firstId)
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId))
                .andExpect(jsonPath("$.status").value("PLACED"));
    }

    private JsonNode provisionActors() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private String createOrder(String customerToken, String restaurantId, String idemKey) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurant_id": "%s",
                                  "items": [{"name": "Biryani", "quantity": 1, "unit_price": 250.0}],
                                  "delivery_location": {"lat": 12.975, "lng": 77.600}
                                }
                                """.formatted(restaurantId)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("id").asText();
    }
}
