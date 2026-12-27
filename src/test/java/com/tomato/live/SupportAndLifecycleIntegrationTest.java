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

import java.time.Instant;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupportAndLifecycleIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void fullOrderLifecycleWithGroundedAiSupportAndEta() throws Exception {
        MvcResult actorsRes = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode actors = objectMapper.readTree(actorsRes.getResponse().getContentAsString());

        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        // Create order
        MvcResult orderRes = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "life-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurant_id": "%s",
                                  "items": [{"name": "Idli", "quantity": 2, "unit_price": 60.0}],
                                  "delivery_location": {"lat": 12.9850, "lng": 77.6100}
                                }
                                """.formatted(restaurantId)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(orderRes.getResponse().getContentAsString()).path("id").asText();

        // AI support before payment -> grounded PLACED + PAYMENT_PENDING
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id":"%s","question":"Where is my order and why is it late?"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.grounded").value(true))
                .andExpect(jsonPath("$.order_status").value("PLACED"))
                .andExpect(jsonPath("$.delay_reason").value("PAYMENT_PENDING"))
                .andExpect(jsonPath("$.answer").value(containsString("PLACED")))
                .andExpect(jsonPath("$.tool_calls.length()").value(3));

        // Sign & deliver payment webhook
        byte[] wh = objectMapper.writeValueAsBytes(Map.of(
                "id", "evt_life_" + orderId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 120.0)
        ));
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + PaymentWebhookVerifier.computeSignatureHex("whsec_aiopen_r2_test", ts, wh);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(wh))
                .andExpect(status().isOk());

        // Move ACCEPTED -> READY (triggers async dispatch worker)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());

        // Poll rider offers until async worker creates an offer
        String offerId = null;
        for (int attempt = 0; attempt < 25; attempt++) {
            MvcResult offersRes = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode offers = objectMapper.readTree(offersRes.getResponse().getContentAsString()).path("offers");
            if (offers.isArray() && offers.size() > 0) {
                for (JsonNode o : offers) {
                    if (orderId.equals(o.path("order_id").asText())) {
                        offerId = o.path("offer_id").asText();
                        break;
                    }
                }
            }
            if (offerId != null) break;
            Thread.sleep(100);
        }
        assertTrue(offerId != null, "Async dispatch worker must offer READY order to nearby rider");

        // Rider accepts
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Rider picks up & pings location closer to customer -> ETA computed
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9800,\"lng\":77.6050,\"speed_mps\":8.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tracked_orders_updated").value(1));

        // Verify order returns live rider location & positive ETA
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(riderId))
                .andExpect(jsonPath("$.rider_location.lat").value(12.98))
                .andExpect(jsonPath("$.eta_stage").value("EN_ROUTE_TO_CUSTOMER"));

        // Rider delivers
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // OpenAPI docs available
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk());
    }
}
