package com.tomato.live.payment;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Verifies X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 * with constant-time comparison and timestamp replay protection.
 */
@Component
public class PaymentWebhookVerifier {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private final String webhookSecret;
    private final long toleranceSeconds;

    public PaymentWebhookVerifier(AppProperties properties) {
        this.webhookSecret = properties.payment().webhookSecret();
        this.toleranceSeconds = properties.payment().toleranceSeconds();
    }

    public long verifyAndExtractTimestamp(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("MISSING_SIGNATURE", "X-Signature header is required");
        }

        String timestampPart = null;
        String sigPart = null;
        for (String token : signatureHeader.split(",")) {
            String trimmed = token.trim();
            if (trimmed.startsWith("t=")) {
                timestampPart = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                sigPart = trimmed.substring(3).trim();
            }
        }

        if (timestampPart == null || timestampPart.isBlank() || sigPart == null || sigPart.isBlank()) {
            throw ApiException.unauthorized("MALFORMED_SIGNATURE",
                    "X-Signature must be formatted as t=<unix_seconds>,v1=<hex_hmac>");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampPart);
        } catch (NumberFormatException e) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP", "Signature timestamp must be unix seconds");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > toleranceSeconds) {
            throw ApiException.unauthorized("SIGNATURE_TIMESTAMP_EXPIRED",
                    "Webhook signature timestamp is outside allowed tolerance window (" + toleranceSeconds + "s)");
        }

        String expectedHex = computeSignatureHex(webhookSecret, timestamp, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = sigPart.toLowerCase().getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }

        return timestamp;
    }

    public static String computeSignatureHex(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 webhook signature", e);
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute SHA-256 hash", e);
        }
    }
}
