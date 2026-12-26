package com.naveed.tomato_live.tracking;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Realtime tracking over SSE. Keeps a list of open connections per order and pushes snapshots to them. */
@Service
public class TrackingService {
    private static final double SPEED_KMH = 20.0; // assumed average city bike speed for ETA

    private final JdbcTemplate jdbc;
    private final Map<UUID, List<SseEmitter>> subs = new ConcurrentHashMap<>();

    public TrackingService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public SseEmitter subscribe(UUID orderId) {
        SseEmitter em = new SseEmitter(0L); // 0 = no server-side timeout
        List<SseEmitter> list = subs.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
        list.add(em);
        Runnable remove = () -> list.remove(em);
        em.onCompletion(remove);
        em.onTimeout(remove);
        em.onError(e -> remove.run());
        send(em, snapshot(orderId), list); // first event = current state, so the client is never blank
        return em;
    }

    /** Push the latest state of this order to everyone watching it. */
    public void publish(UUID orderId) {
        List<SseEmitter> list = subs.get(orderId);
        if (list == null || list.isEmpty()) return;
        Map<String, Object> snap = snapshot(orderId);
        for (SseEmitter em : list) send(em, snap, list);
    }

    /** Called when a rider pings location: update every watched order this rider carries. */
    public void publishForRider(UUID riderId) {
        if (subs.isEmpty()) return; // nobody is watching, skip the DB query
        List<UUID> ids = jdbc.queryForList(
                "select id from orders where rider_id = ? and status in ('READY','PICKED_UP')", UUID.class, riderId);
        ids.forEach(this::publish);
    }

    /** Heartbeat every 15s: keeps proxies from closing idle streams and refreshes ETA. */
    @Scheduled(fixedDelay = 15000)
    public void heartbeat() {
        subs.keySet().forEach(this::publish);
        subs.entrySet().removeIf(e -> e.getValue().isEmpty());
    }

    private void send(SseEmitter em, Map<String, Object> data, List<SseEmitter> list) {
        if (data == null) return;
        try {
            synchronized (em) { // SseEmitter is not thread-safe
                em.send(SseEmitter.event().name("update").data(data));
            }
        } catch (Exception e) {
            list.remove(em);
        }
    }

    /** Current status + rider position + ETA, built only from DB data. */
    public Map<String, Object> snapshot(UUID orderId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select o.status, o.rider_id, o.delivery_lat, o.delivery_lng,
                       r.lat as rlat, r.lng as rlng,
                       extract(epoch from (now() - r.last_seen_at))::bigint as seen_ago,
                       q.lat as qlat, q.lng as qlng
                from orders o
                join restaurants q on q.user_id = o.restaurant_id
                left join riders r on r.user_id = o.rider_id
                where o.id = ?""", orderId);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        String status = (String) r.get("status");
        double dLat = num(r.get("delivery_lat")), dLng = num(r.get("delivery_lng"));
        double qLat = num(r.get("qlat")), qLng = num(r.get("qlng"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", orderId);
        out.put("status", status);

        Map<String, Object> rider = null;
        if (r.get("rider_id") != null && r.get("rlat") != null) {
            rider = new LinkedHashMap<>();
            rider.put("id", r.get("rider_id"));
            rider.put("lat", r.get("rlat"));
            rider.put("lng", r.get("rlng"));
            rider.put("last_seen_seconds_ago", r.get("seen_ago"));
        }
        out.put("rider", rider);

        Long eta = null;
        if (status.equals("DELIVERED")) {
            eta = 0L;
        } else if (!status.equals("CANCELLED")) {
            double km;
            long buffer = 0; // rough waiting time for steps that have no distance
            if (rider != null) {
                double rLat = num(r.get("rlat")), rLng = num(r.get("rlng"));
                km = status.equals("PICKED_UP") ? Geo.km(rLat, rLng, dLat, dLng)
                        : Geo.km(rLat, rLng, qLat, qLng) + Geo.km(qLat, qLng, dLat, dLng);
            } else {
                km = Geo.km(qLat, qLng, dLat, dLng);
                buffer = status.equals("READY") ? 180 : 900; // finding rider / food still being prepared
            }
            eta = Math.max(0, Math.round(km / SPEED_KMH * 3600) + buffer);
        }
        out.put("eta_seconds", eta);
        return out;
    }

    private static double num(Object o) { return ((Number) o).doubleValue(); }
}