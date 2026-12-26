package com.naveed.tomato_live.dispatch;

import com.naveed.tomato_live.common.ApiException;
import com.naveed.tomato_live.orders.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dispatch = a background worker (not inside any HTTP request).
 *  - every 500 ms it expires old offers and offers READY orders to the nearest free rider
 *  - riders accept via accept(); locks + a unique index guarantee no double assignment
 */
@Service
public class DispatchService {
    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrderService orders;
    private final double radiusKm;
    private final int offerSeconds;
    private final int offlineSeconds;

    public DispatchService(JdbcTemplate jdbc, TransactionTemplate tx, OrderService orders,
                           @Value("${app.dispatch.radius-km}") double radiusKm,
                           @Value("${app.dispatch.offer-seconds}") int offerSeconds,
                           @Value("${app.dispatch.offline-seconds}") int offlineSeconds) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orders = orders;
        this.radiusKm = radiusKm;
        this.offerSeconds = offerSeconds;
        this.offlineSeconds = offlineSeconds;
    }

    @Scheduled(fixedDelay = 500)
    public void tick() {
        try {
            tx.executeWithoutResult(s -> {
                // offer not accepted within the window -> expire it, the next tick offers to the next rider
                jdbc.update("update offers set status = 'EXPIRED' where status = 'OFFERED' and expires_at < now()");
                offerReadyOrders();
            });
        } catch (Exception e) {
            log.warn("dispatch tick failed: {}", e.toString());
        }
    }

    private void offerReadyOrders() {
        // SKIP LOCKED: if somebody else holds an order row, skip it instead of waiting
        List<Map<String, Object>> ready = jdbc.queryForList("""
                select o.id, q.lat, q.lng
                from orders o join restaurants q on q.user_id = o.restaurant_id
                where o.status = 'READY' and o.rider_id is null
                  and not exists (select 1 from offers f where f.order_id = o.id and f.status = 'OFFERED')
                order by o.updated_at
                limit 100
                for update of o skip locked""");
        for (Map<String, Object> row : ready) {
            UUID orderId = (UUID) row.get("id");
            UUID rider = nearestRider(orderId, ((Number) row.get("lat")).doubleValue(), ((Number) row.get("lng")).doubleValue());
            if (rider != null) {
                jdbc.update("""
                        insert into offers(id, order_id, rider_id, status, expires_at)
                        values (?, ?, ?, 'OFFERED', now() + make_interval(secs => ?))""",
                        UUID.randomUUID(), orderId, rider, (double) offerSeconds);
            }
        }
    }

    /** Nearest rider who: pinged in the last 60s, is within radius, has spare capacity, and was not just offered this order. */
    private UUID nearestRider(UUID orderId, double lat, double lng) {
        List<UUID> found = jdbc.queryForList("""
                select x.user_id from (
                  select r.user_id, r.capacity,
                         6371 * acos(least(1.0, greatest(-1.0,
                           cos(radians(?)) * cos(radians(r.lat)) * cos(radians(r.lng) - radians(?))
                           + sin(radians(?)) * sin(radians(r.lat))))) as km
                  from riders r
                  where r.lat is not null and r.last_seen_at > now() - make_interval(secs => ?)
                ) x
                where x.km <= ?
                  and not exists (select 1 from offers f where f.order_id = ? and f.rider_id = x.user_id
                                  and f.created_at > now() - interval '2 minutes')
                  and (select count(*) from orders a where a.rider_id = x.user_id and a.status in ('READY','PICKED_UP'))
                    + (select count(*) from offers f2 where f2.rider_id = x.user_id and f2.status = 'OFFERED') < x.capacity
                order by x.km
                limit 1""", UUID.class, lat, lng, lat, (double) offlineSeconds, radiusKm, orderId);
        return found.isEmpty() ? null : found.get(0);
    }

    public List<Map<String, Object>> openOffers(UUID riderId) {
        return jdbc.queryForList("""
                select id as offer_id, order_id from offers
                where rider_id = ? and status = 'OFFERED' and expires_at > now()
                order by created_at""", riderId);
    }

    /**
     * Accept an offer. Lock order: order row first, then rider row (always the same order => no deadlock).
     * Safety nets: (1) order row lock, (2) conditional UPDATE on the offer, (3) unique index on open offers.
     * Accepting after the 30s window returns 409 OFFER_EXPIRED.
     */
    @Transactional
    public Map<String, Object> accept(UUID riderId, UUID offerId) {
        List<Map<String, Object>> offerRows = jdbc.queryForList("select order_id, rider_id from offers where id = ?", offerId);
        if (offerRows.isEmpty()) throw new ApiException(404, "OFFER_NOT_FOUND", "Offer not found");
        if (!riderId.equals(offerRows.get(0).get("rider_id")))
            throw new ApiException(403, "FORBIDDEN", "This offer is not yours");
        UUID orderId = (UUID) offerRows.get(0).get("order_id");

        // 1. lock the order: only one rider can be inside this block for this order
        List<Map<String, Object>> o = jdbc.queryForList("select status, rider_id from orders where id = ? for update", orderId);
        if (o.isEmpty() || !"READY".equals(o.get(0).get("status")) || o.get(0).get("rider_id") != null)
            throw new ApiException(409, "ORDER_UNAVAILABLE", "Order is no longer available");

        // 2. lock the rider: capacity check cannot race with the rider accepting another order
        Integer capacity = jdbc.queryForObject("select capacity from riders where user_id = ? for update", Integer.class, riderId);
        Integer active = jdbc.queryForObject(
                "select count(*) from orders where rider_id = ? and status in ('READY','PICKED_UP')", Integer.class, riderId);
        if (capacity == null || active == null || active >= capacity)
            throw new ApiException(409, "AT_CAPACITY", "Rider is already carrying the maximum number of orders");

        // 3. conditional update: succeeds only if the offer is still OFFERED and not past its deadline
        int updated = jdbc.update(
                "update offers set status = 'ACCEPTED' where id = ? and status = 'OFFERED' and expires_at > now()", offerId);
        if (updated == 0) throw new ApiException(409, "OFFER_EXPIRED", "Offer expired or already handled");

        jdbc.update("update orders set rider_id = ?, updated_at = now() where id = ?", riderId, orderId);
        return orders.get(orderId);
    }
}