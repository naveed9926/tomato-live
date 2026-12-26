package com.naveed.tomato_live.dispatch;

import com.naveed.tomato_live.auth.Auth;
import com.naveed.tomato_live.auth.CurrentUser;
import com.naveed.tomato_live.common.ApiException;
import com.naveed.tomato_live.tracking.TrackingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class RiderController {
    public record Loc(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                      @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    private final JdbcTemplate jdbc;
    private final DispatchService dispatch;
    private final TrackingService tracking;

    public RiderController(JdbcTemplate jdbc, DispatchService dispatch, TrackingService tracking) {
        this.jdbc = jdbc;
        this.dispatch = dispatch;
        this.tracking = tracking;
    }

    private void checkSelf(CurrentUser u, UUID riderId) {
        if (u.role().equals("RIDER") && !u.id().equals(riderId))
            throw new ApiException(403, "FORBIDDEN", "You can only act as yourself");
    }

    /**
     * Location ping (every ~5s per rider). One UPDATE by primary key on the riders row = very cheap write.
     * We store only the latest point + last_seen_at; "offline" = last_seen_at older than 60s.
     */
    @PostMapping("/api/riders/{id}/location")
    public Map<String, Object> location(HttpServletRequest req, @PathVariable UUID id, @RequestBody @Valid Loc body) {
        CurrentUser u = Auth.require(req, "RIDER", "ADMIN");
        checkSelf(u, id);
        int n = jdbc.update("update riders set lat = ?, lng = ?, last_seen_at = now() where user_id = ?",
                body.lat(), body.lng(), id);
        if (n == 0) throw new ApiException(404, "RIDER_NOT_FOUND", "Rider not found");
        tracking.publishForRider(id);
        return Map.of("ok", true);
    }

    @GetMapping("/api/riders/{id}/offers")
    public Map<String, Object> offers(HttpServletRequest req, @PathVariable UUID id) {
        CurrentUser u = Auth.require(req, "RIDER", "ADMIN");
        checkSelf(u, id);
        List<Map<String, Object>> list = dispatch.openOffers(id);
        return Map.of("offers", list);
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
    public Map<String, Object> accept(HttpServletRequest req, @PathVariable UUID id, @PathVariable UUID offerId) {
        CurrentUser u = Auth.require(req, "RIDER");
        checkSelf(u, id);
        Map<String, Object> order = dispatch.accept(id, offerId);
        tracking.publish((UUID) order.get("id"));
        return order;
    }
}