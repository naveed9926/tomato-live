package com.naveed.tomato_live.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.naveed.tomato_live.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class AuthController {
    private static final List<String> PUBLIC_ROLES = List.of("CUSTOMER", "RESTAURANT", "RIDER");

    public record RegisterReq(@NotBlank String name, @NotBlank @Email String email,
                              @NotBlank @Size(min = 8, message = "must be at least 8 characters") String password,
                              @NotBlank String role, Double lat, Double lng,
                              @JsonProperty("admin_key") String adminKey) {}

    public record LoginReq(@NotBlank @Email String email, @NotBlank String password) {}

    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final String adminKey;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AuthController(JdbcTemplate jdbc, JwtService jwt, @Value("${app.admin-key}") String adminKey) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.adminKey = adminKey;
    }

    @PostMapping("/api/auth/register")
    @Transactional
    public Map<String, Object> register(@RequestBody @Valid RegisterReq r) {
        String role = r.role().toUpperCase();
        boolean adminOk = role.equals("ADMIN") && !adminKey.isBlank() && adminKey.equals(r.adminKey());
        if (!PUBLIC_ROLES.contains(role) && !adminOk)
            throw new ApiException(400, "VALIDATION_ERROR", "role must be CUSTOMER, RESTAURANT or RIDER");

        UUID id = UUID.randomUUID();
        jdbc.update("insert into users(id, name, role, email, password_hash) values (?,?,?,?,?)",
                id, r.name(), role, r.email().toLowerCase(), encoder.encode(r.password()));
        if (role.equals("RIDER")) {
            jdbc.update("insert into riders(user_id, capacity) values (?, 2)", id);
        } else if (role.equals("RESTAURANT")) {
            // default location = Pune if none given
            jdbc.update("insert into restaurants(user_id, name, lat, lng) values (?,?,?,?)", id, r.name(),
                    r.lat() != null ? r.lat() : 18.5204, r.lng() != null ? r.lng() : 73.8567);
        }
        return Map.of("id", id, "role", role, "token", jwt.create(id, role));
    }

    @PostMapping("/api/auth/login")
    public Map<String, Object> login(@RequestBody @Valid LoginReq r) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, role, password_hash from users where email = ?", r.email().toLowerCase());
        // same message for unknown email and wrong password, so attackers cannot probe emails
        if (rows.isEmpty() || !encoder.matches(r.password(), (String) rows.get(0).get("password_hash")))
            throw new ApiException(401, "INVALID_CREDENTIALS", "Wrong email or password");
        UUID id = (UUID) rows.get(0).get("id");
        String role = (String) rows.get(0).get("role");
        return Map.of("token", jwt.create(id, role), "id", id, "role", role);
    }
}