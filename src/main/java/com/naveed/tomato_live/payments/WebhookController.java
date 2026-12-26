package com.naveed.tomato_live.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.naveed.tomato_live.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class WebhookController {
    private static final long TOLERANCE_SECONDS = 300; // reject old signatures: stops replay of captured requests

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final byte[] secret;

    public WebhookController(JdbcTemplate jdbc, ObjectMapper om, @Value("${app.webhook-secret}") String secret) {
        this.jdbc = jdbc;
        this.om = om;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/api/payments/webhook")
    @Transactional
    public Map<String, Object> handle(@RequestBody byte[] raw,
                                      @RequestHeader(value = "X-Signature", required = false) String signature) {
        verify(raw, signature); // verify the RAW bytes first, parse JSON only after

        JsonNode ev;
        try {
            ev = om.readTree(raw);
        } catch (IOException e) {
            throw new ApiException(400, "BAD_REQUEST", "Body is not valid JSON");
        }
        String eventId = ev.path("id").asText("");
        if (eventId.isBlank()) throw new ApiException(400, "VALIDATION_ERROR", "Event id missing");
        if (!"payment.succeeded".equals(ev.path("type").asText())) return Map.of("status", "ignored");

        UUID orderId;
        try {
            orderId = UUID.fromString(ev.path("data").path("order_id").asText());
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "VALIDATION_ERROR", "data.order_id invalid");
        }
        JsonNode amountNode = ev.path("data").path("amount");
        if (!amountNode.isNumber()) throw new ApiException(400, "VALIDATION_ERROR", "data.amount must be a number");

        List<BigDecimal> totals = jdbc.queryForList("select total from orders where id = ? for update", BigDecimal.class, orderId);
        if (totals.isEmpty()) throw new ApiException(404, "ORDER_NOT_FOUND", "Order not found");
        if (totals.get(0).compareTo(amountNode.decimalValue()) != 0)
            throw new ApiException(400, "AMOUNT_MISMATCH", "Amount does not match order total");

        // Replay protection: event id is a primary key. Second insert of the same id inserts 0 rows.
        // Inserting the id and marking PAID happen in ONE transaction, so both happen or neither.
        int fresh = jdbc.update("insert into processed_events(event_id) values (?) on conflict do nothing", eventId);
        if (fresh == 0) return Map.of("status", "duplicate");

        jdbc.update("update orders set payment_status = 'PAID', updated_at = now() where id = ?", orderId);
        return Map.of("status", "processed");
    }

    private void verify(byte[] raw, String header) {
        if (header == null || header.isBlank()) throw invalid();
        String t = null, v1 = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && kv[0].equals("t")) t = kv[1];
            if (kv.length == 2 && kv[0].equals("v1")) v1 = kv[1];
        }
        if (t == null || v1 == null) throw invalid();
        long ts;
        try {
            ts = Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw invalid();
        }
        if (Math.abs(Instant.now().getEpochSecond() - ts) > TOLERANCE_SECONDS) throw invalid();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            byte[] expected = mac.doFinal(raw);
            byte[] given = HexFormat.of().parseHex(v1);
            if (!MessageDigest.isEqual(expected, given)) throw invalid(); // constant-time compare
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw invalid();
        }
    }

    private ApiException invalid() {
        return new ApiException(401, "INVALID_SIGNATURE", "Webhook signature invalid");
    }
}