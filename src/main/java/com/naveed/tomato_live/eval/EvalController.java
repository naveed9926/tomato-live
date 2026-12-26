package com.naveed.tomato_live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.naveed.tomato_live.auth.JwtService;
import com.naveed.tomato_live.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/** Test hook for the automated evaluator. Only works when EVAL_ENABLED=true, otherwise 404. */
@RestController
public class EvalController {
    public record Near(@NotNull Double lat, @NotNull Double lng) {}

    public record Req(@NotNull @Min(0) @Max(2000) Integer riders,
                      @NotNull @Min(0) @Max(2000) Integer restaurants,
                      @NotNull @Min(0) @Max(2000) Integer customers,
                      @NotNull @Valid Near near,
                      @JsonProperty("rider_capacity") Integer riderCapacity) {}

    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final boolean enabled;
    private final Random rnd = new Random();

    public EvalController(JdbcTemplate jdbc, JwtService jwt, @Value("${app.eval-enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.enabled = enabled;
    }

    @PostMapping("/api/eval/actors")
    @Transactional
    public Map<String, Object> actors(@RequestBody @Valid Req r) {
        if (!enabled) throw new ApiException(404, "NOT_FOUND", "Not found");
        int capacity = r.riderCapacity() == null ? 2 : r.riderCapacity();

        List<Object[]> users = new ArrayList<>();
        List<Object[]> riderRows = new ArrayList<>();
        List<Object[]> restRows = new ArrayList<>();
        List<Map<String, Object>> riders = new ArrayList<>();
        List<Map<String, Object>> restaurants = new ArrayList<>();
        List<Map<String, Object>> customers = new ArrayList<>();

        for (int i = 0; i < r.riders(); i++) {
            UUID id = UUID.randomUUID();
            users.add(new Object[]{id, "rider-" + i, "RIDER"});
            riderRows.add(new Object[]{id, capacity, jitterLat(r.near()), jitterLng(r.near())});
            riders.add(actor(id, "RIDER", Map.of("capacity", capacity)));
        }
        for (int i = 0; i < r.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            users.add(new Object[]{id, "restaurant-" + i, "RESTAURANT"});
            restRows.add(new Object[]{id, "restaurant-" + i, jitterLat(r.near()), jitterLng(r.near())});
            restaurants.add(actor(id, "RESTAURANT", Map.of()));
        }
        for (int i = 0; i < r.customers(); i++) {
            UUID id = UUID.randomUUID();
            users.add(new Object[]{id, "customer-" + i, "CUSTOMER"});
            customers.add(actor(id, "CUSTOMER", Map.of()));
        }
        jdbc.batchUpdate("insert into users(id, name, role) values (?,?,?)", users);
        jdbc.batchUpdate("insert into riders(user_id, capacity, lat, lng, last_seen_at) values (?,?,?,?, now())", riderRows);
        jdbc.batchUpdate("insert into restaurants(user_id, name, lat, lng) values (?,?,?,?)", restRows);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("riders", riders);
        out.put("restaurants", restaurants);
        out.put("customers", customers);
        return out;
    }

    private Map<String, Object> actor(UUID id, String role, Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("token", jwt.create(id, role));
        m.putAll(extra);
        return m;
    }

    // ~0.018 degrees is about 2 km, so actors land within 2 km of "near"
    private double jitterLat(Near n) { return n.lat() + (rnd.nextDouble() - 0.5) * 0.036; }
    private double jitterLng(Near n) { return n.lng() + (rnd.nextDouble() - 0.5) * 0.036 / Math.cos(Math.toRadians(n.lat())); }
}