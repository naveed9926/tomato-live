package com.naveed.tomato_live.orders;

import com.naveed.tomato_live.auth.Auth;
import com.naveed.tomato_live.auth.CurrentUser;
import com.naveed.tomato_live.common.ApiException;
import com.naveed.tomato_live.tracking.TrackingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;

@RestController
public class OrderController {
    public record StatusReq(@NotBlank String status) {}

    private final OrderService orders;
    private final TrackingService tracking;

    public OrderController(OrderService orders, TrackingService tracking) {
        this.orders = orders;
        this.tracking = tracking;
    }

    @PostMapping("/api/orders")
    public ResponseEntity<Map<String, Object>> create(HttpServletRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody @Valid OrderService.CreateOrder body) {
        CurrentUser u = Auth.require(req, "CUSTOMER");
        if (key == null || key.isBlank())
            throw new ApiException(400, "VALIDATION_ERROR", "Idempotency-Key header is required");
        OrderService.Created c = orders.create(u.id(), key.trim(), body);
        // 201 for a new order, 200 when the same key replays and returns the original
        return ResponseEntity.status(c.created() ? 201 : 200).body(c.order());
    }

    @GetMapping("/api/orders/{id}")
    public Map<String, Object> get(HttpServletRequest req, @PathVariable UUID id) {
        CurrentUser u = Auth.require(req);
        Map<String, Object> o = orders.get(id);
        orders.assertCanRead(u, o);
        return o;
    }

    @PostMapping("/api/orders/{id}/status")
    public Map<String, Object> status(HttpServletRequest req, @PathVariable UUID id, @RequestBody @Valid StatusReq body) {
        CurrentUser u = Auth.require(req);
        Map<String, Object> o = orders.changeStatus(u, id, body.status());
        tracking.publish(id); // push the new status to anyone watching
        return o;
    }

    /** Server-Sent Events: customer (or restaurant/rider/admin of the order) watches live updates. */
    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(HttpServletRequest req, @PathVariable UUID id) {
        CurrentUser u = Auth.require(req);
        orders.assertCanRead(u, orders.get(id));
        return tracking.subscribe(id);
    }
}