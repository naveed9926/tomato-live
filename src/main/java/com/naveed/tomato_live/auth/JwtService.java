package com.naveed.tomato_live.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/** Minimal HS256 JWT: base64url(header).base64url(payload).base64url(HMAC). Written by hand so every line is explainable. */
@Service
public class JwtService {
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private final byte[] secret;
    private final ObjectMapper om;

    public JwtService(@Value("${app.jwt-secret}") String secret, ObjectMapper om) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.om = om;
    }

    public String create(UUID userId, String role) {
        try {
            String header = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            long exp = Instant.now().plusSeconds(7 * 24 * 3600).getEpochSecond();
            String payload = B64.encodeToString(om.writeValueAsBytes(
                    Map.of("sub", userId.toString(), "role", role, "exp", exp)));
            String sig = B64.encodeToString(hmac((header + "." + payload).getBytes(StandardCharsets.UTF_8)));
            return header + "." + payload + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns null if the token is forged, malformed or expired. */
    public CurrentUser parse(String token) {
        try {
            String[] p = token.split("\\.");
            if (p.length != 3) return null;
            byte[] expected = hmac((p[0] + "." + p[1]).getBytes(StandardCharsets.UTF_8));
            byte[] actual = Base64.getUrlDecoder().decode(p[2]);
            if (!MessageDigest.isEqual(expected, actual)) return null; // constant-time compare
            JsonNode n = om.readTree(Base64.getUrlDecoder().decode(p[1]));
            if (n.get("exp").asLong() < Instant.now().getEpochSecond()) return null;
            return new CurrentUser(UUID.fromString(n.get("sub").asText()), n.get("role").asText());
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] hmac(byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(data);
    }
}