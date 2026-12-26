package com.naveed.tomato_live.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.naveed.tomato_live.auth.Auth;
import com.naveed.tomato_live.auth.CurrentUser;
import com.naveed.tomato_live.common.ApiException;
import com.naveed.tomato_live.orders.OrderService;
import com.naveed.tomato_live.tracking.TrackingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/**
 * Support assistant. Design rule: the answer is built ONLY from data returned by "tools"
 * (find_latest_order, get_order, get_order_timeline, get_rider_location_and_eta).
 * No tool data => no claim. The status is never invented.
 * The text composer is rule-based here; an LLM could replace it later but would still only see tool output.
 */
@RestController
public class SupportController {
    public record Ask(@JsonProperty("order_id") UUID orderId, @NotBlank String question) {}

    private final JdbcTemplate jdbc;
    private final OrderService orders;
    private final TrackingService tracking;

    public SupportController(JdbcTemplate jdbc, OrderService orders, TrackingService tracking) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.tracking = tracking;
    }

    @PostMapping("/api/support/ask")
    public Map<String, Object> ask(HttpServletRequest req, @RequestBody @Valid Ask body) {
        CurrentUser u = Auth.require(req, "CUSTOMER", "ADMIN");
        List<String> tools = new ArrayList<>();
        Map<String, Object> res = new LinkedHashMap<>();

        // tool: find_latest_order (only when the customer did not give an order id)
        UUID orderId = body.orderId();
        if (orderId == null) {
            tools.add("find_latest_order");
            List<UUID> latest = jdbc.queryForList(
                    "select id from orders where customer_id = ? order by created_at desc limit 1", UUID.class, u.id());
            if (latest.isEmpty()) {
                res.put("answer", "I could not find any order on your account.");
                res.put("intent", classifyIntent(body.question()));
                res.put("tools_called", tools);
                return res;
            }
            orderId = latest.get(0);
        }

        // tool: get_order
        tools.add("get_order");
        Map<String, Object> order = orders.get(orderId);
        if (u.role().equals("CUSTOMER") && !u.id().equals(order.get("customer_id")))
            throw new ApiException(403, "FORBIDDEN", "This order is not yours");
        String status = (String) order.get("status");
        String payment = (String) order.get("payment_status");

        // tool: get_order_timeline (how long in the current status)
        tools.add("get_order_timeline");
        List<Map<String, Object>> ev = jdbc.queryForList(
                "select extract(epoch from (now() - at))::bigint as secs from order_events where order_id = ? order by id desc limit 1", orderId);
        long minsInStatus = ev.isEmpty() ? 0 : ((Number) ev.get(0).get("secs")).longValue() / 60;

        // tool: get_rider_location_and_eta
        tools.add("get_rider_location_and_eta");
        Map<String, Object> snap = tracking.snapshot(orderId);
        @SuppressWarnings("unchecked")
        Map<String, Object> rider = snap == null ? null : (Map<String, Object>) snap.get("rider");
        Object etaSec = snap == null ? null : snap.get("eta_seconds");
        long etaMin = etaSec == null ? -1 : Math.max(1, ((Number) etaSec).longValue() / 60);
        boolean riderOffline = rider != null && rider.get("last_seen_seconds_ago") != null
                && ((Number) rider.get("last_seen_seconds_ago")).longValue() > 60;

        String[] reason = classifyDelay(status, payment, rider != null, riderOffline);
        String intent = classifyIntent(body.question());
        String answer;
        if (intent.equals("WHERE_IS_MY_ORDER")) {
            answer = whereIs(status, rider, etaMin, riderOffline);
        } else if (intent.equals("WHY_IS_IT_LATE")) {
            answer = status.equals("DELIVERED") || status.equals("CANCELLED")
                    ? "Your order is " + status.toLowerCase() + ", so it is not in transit."
                    : reason[1] + " It has been in this step for about " + minsInStatus + " min."
                      + (etaMin >= 0 ? " Current estimate: about " + etaMin + " min." : "");
        } else {
            answer = "I can help with 'where is my order?' and 'why is it late?'. Your order is currently " + status + ".";
        }

        res.put("order_id", orderId);
        res.put("answer", answer);
        res.put("intent", intent);
        res.put("order_status", status);
        res.put("delay_reason", reason[0]);
        res.put("tools_called", tools);
        return res;
    }

    private String classifyIntent(String q) {
        String s = q.toLowerCase();
        if (s.contains("late") || s.contains("delay") || s.contains("why") || s.contains("slow") || s.contains("taking so long"))
            return "WHY_IS_IT_LATE";
        if (s.contains("where") || s.contains("status") || s.contains("track") || s.contains("eta") || s.contains("when"))
            return "WHERE_IS_MY_ORDER";
        return "OTHER";
    }

    /** Returns {code, explanation}. Delay reasons come only from real order/rider state. */
    private String[] classifyDelay(String status, String payment, boolean hasRider, boolean riderOffline) {
        return switch (status) {
            case "PLACED" -> payment.equals("PAID")
                    ? new String[]{"WAITING_FOR_RESTAURANT", "Payment is done and we are waiting for the restaurant to accept."}
                    : new String[]{"PAYMENT_PENDING", "We have not received your payment yet, so the restaurant has not been notified."};
            case "ACCEPTED" -> new String[]{"RESTAURANT_PREPARING", "The restaurant accepted your order and is still preparing it."};
            case "READY" -> !hasRider
                    ? new String[]{"NO_RIDER_ASSIGNED", "Your food is ready but no rider has accepted it yet; we keep offering it to the nearest riders."}
                    : riderOffline
                    ? new String[]{"RIDER_OFFLINE", "A rider is assigned but has not sent a location update for over a minute."}
                    : new String[]{"RIDER_TO_RESTAURANT", "A rider is on the way to the restaurant to pick up your food."};
            case "PICKED_UP" -> riderOffline
                    ? new String[]{"RIDER_OFFLINE", "Your rider has not sent a location update for over a minute."}
                    : new String[]{"IN_TRANSIT", "Your rider has picked up the food and is on the way."};
            case "DELIVERED" -> new String[]{"NONE", "Delivered."};
            default -> new String[]{"NONE", "Cancelled."};
        };
    }

    private String whereIs(String status, Map<String, Object> rider, long etaMin, boolean riderOffline) {
        String eta = etaMin >= 0 ? " Estimated arrival in about " + etaMin + " min." : "";
        return switch (status) {
            case "PLACED" -> "Your order is placed and waiting for the restaurant to accept it.";
            case "ACCEPTED" -> "The restaurant is preparing your order." + eta;
            case "READY" -> rider == null ? "Your food is ready and we are finding a rider." + eta
                    : "Your food is ready and a rider is heading to the restaurant." + eta;
            case "PICKED_UP" -> "Your order is on the way."
                    + (rider != null ? " Rider position: " + rider.get("lat") + ", " + rider.get("lng") + "." : "")
                    + (riderOffline ? " (Rider location is stale.)" : "") + eta;
            case "DELIVERED" -> "Your order has been delivered.";
            default -> "This order was cancelled.";
        };
    }
}