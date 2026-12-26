package com.naveed.tomato_live.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.naveed.tomato_live.auth.CurrentUser;
import com.naveed.tomato_live.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderService {
    public record Item(@NotBlank String name, @Min(1) int qty, @NotNull @DecimalMin("0") BigDecimal price) {}
    public record Delivery(@NotNull Double lat, @NotNull Double lng) {}
    public record CreateOrder(@JsonProperty("restaurant_id") @NotNull UUID restaurantId,
                              @NotEmpty @Valid List<Item> items,
                              @NotNull @Valid Delivery delivery) {}
    public record Created(Map<String, Object> order, boolean created) {}

    private static final String COLS = "id, customer_id, restaurant_id, status, payment_status, total, items::text AS items, "
            + "delivery_lat, delivery_lng, rider_id, updated_at::text AS updated_at";

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public OrderService(JdbcTemplate jdbc, ObjectMapper om) {
        this.jdbc = jdbc;
        this.om = om;
    }

    /**
     * Idempotent create. UNIQUE(customer_id, idempotency_key) + ON CONFLICT DO NOTHING means:
     * even if two identical requests arrive at the same millisecond, only one row is inserted;
     * the loser waits for the winner to commit, inserts nothing, and then reads the winner's row.
     */
    @Transactional
    public Created create(UUID customerId, String key, CreateOrder req) {
        Integer found = jdbc.queryForObject("select count(*) from restaurants where user_id = ?", Integer.class, req.restaurantId());
        if (found == null || found == 0) throw new ApiException(404, "RESTAURANT_NOT_FOUND", "Restaurant not found");

        // total is computed on the server, never trusted from the client
        BigDecimal total = req.items().stream()
                .map(i -> i.price().multiply(BigDecimal.valueOf(i.qty())))
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        String itemsJson;
        try {
            itemsJson = om.writeValueAsString(req.items());
        } catch (JsonProcessingException e) {
            throw new ApiException(400, "BAD_REQUEST", "Invalid items");
        }

        UUID newId = UUID.randomUUID();
        List<UUID> inserted = jdbc.query("""
                insert into orders (id, customer_id, restaurant_id, status, payment_status, total, items,
                                    delivery_lat, delivery_lng, idempotency_key)
                values (?, ?, ?, 'PLACED', 'PENDING', ?, ?::jsonb, ?, ?, ?)
                on conflict (customer_id, idempotency_key) do nothing
                returning id""",
                (rs, n) -> rs.getObject(1, UUID.class),
                newId, customerId, req.restaurantId(), total, itemsJson,
                req.delivery().lat(), req.delivery().lng(), key);

        if (inserted.isEmpty()) {
            UUID existing = jdbc.queryForObject(
                    "select id from orders where customer_id = ? and idempotency_key = ?", UUID.class, customerId, key);
            return new Created(get(existing), false);
        }
        jdbc.update("insert into order_events(order_id, status) values (?, 'PLACED')", newId);
        return new Created(get(newId), true);
    }

    public Map<String, Object> get(UUID id) {
        List<Map<String, Object>> rows = jdbc.queryForList("select " + COLS + " from orders where id = ?", id);
        if (rows.isEmpty()) throw new ApiException(404, "ORDER_NOT_FOUND", "Order not found");
        return toJson(rows.get(0));
    }

    public void assertCanRead(CurrentUser u, Map<String, Object> order) {
        boolean ok = "ADMIN".equals(u.role())
                || u.id().equals(order.get("customer_id"))
                || u.id().equals(order.get("restaurant_id"))
                || u.id().equals(order.get("rider_id"));
        if (!ok) throw new ApiException(403, "FORBIDDEN", "You cannot view this order");
    }

    /**
     * Change status. SELECT ... FOR UPDATE locks the order row, so two simultaneous
     * changes on the same order run one after another and cannot corrupt the state.
     */
    @Transactional
    public Map<String, Object> changeStatus(CurrentUser u, UUID id, String toRaw) {
        String to = toRaw.toUpperCase();
        if (!OrderStateMachine.isKnown(to)) throw new ApiException(400, "VALIDATION_ERROR", "Unknown status " + toRaw);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "select customer_id, restaurant_id, rider_id, status, payment_status from orders where id = ? for update", id);
        if (rows.isEmpty()) throw new ApiException(404, "ORDER_NOT_FOUND", "Order not found");
        Map<String, Object> o = rows.get(0);

        if (!OrderStateMachine.rolesAllowedFor(to).contains(u.role()))
            throw new ApiException(403, "FORBIDDEN", u.role() + " cannot set status " + to);
        boolean owns = switch (u.role()) {
            case "RESTAURANT" -> u.id().equals(o.get("restaurant_id"));
            case "RIDER" -> u.id().equals(o.get("rider_id"));
            case "CUSTOMER" -> u.id().equals(o.get("customer_id"));
            default -> true; // ADMIN
        };
        if (!owns) throw new ApiException(403, "FORBIDDEN", "This order is not yours");

        String from = (String) o.get("status");
        if (!OrderStateMachine.canMove(from, to))
            throw new ApiException(409, "ILLEGAL_TRANSITION", "Cannot move order from " + from + " to " + to);
        if (to.equals("ACCEPTED") && !"PAID".equals(o.get("payment_status")))
            throw new ApiException(409, "PAYMENT_REQUIRED", "Order cannot be accepted before payment succeeds");

        jdbc.update("update orders set status = ?, updated_at = now() where id = ?", to, id);
        jdbc.update("insert into order_events(order_id, status) values (?, ?)", id, to);
        if (to.equals("CANCELLED"))
            jdbc.update("update offers set status = 'EXPIRED' where order_id = ? and status = 'OFFERED'", id);
        return get(id);
    }

    private Map<String, Object> toJson(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("status", r.get("status"));
        m.put("total", r.get("total"));
        m.put("payment_status", r.get("payment_status"));
        m.put("customer_id", r.get("customer_id"));
        m.put("restaurant_id", r.get("restaurant_id"));
        m.put("rider_id", r.get("rider_id"));
        try {
            m.put("items", om.readValue((String) r.get("items"), Object.class));
        } catch (JsonProcessingException e) {
            m.put("items", List.of());
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("lat", r.get("delivery_lat"));
        d.put("lng", r.get("delivery_lng"));
        m.put("delivery", d);
        m.put("updated_at", r.get("updated_at"));
        return m;
    }
}