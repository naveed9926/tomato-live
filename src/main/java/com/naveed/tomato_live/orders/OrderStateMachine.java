package com.naveed.tomato_live.orders;

import java.util.Map;
import java.util.Set;

/** The ONLY place that knows which order status changes are legal and who may do them. */
public final class OrderStateMachine {
    private OrderStateMachine() {}

    // from -> allowed next statuses. Cancel is possible only before pickup.
    private static final Map<String, Set<String>> NEXT = Map.of(
            "PLACED", Set.of("ACCEPTED", "CANCELLED"),
            "ACCEPTED", Set.of("READY", "CANCELLED"),
            "READY", Set.of("PICKED_UP", "CANCELLED"),
            "PICKED_UP", Set.of("DELIVERED"),
            "DELIVERED", Set.of(),
            "CANCELLED", Set.of());

    public static boolean isKnown(String s) { return NEXT.containsKey(s); }

    public static boolean canMove(String from, String to) {
        return NEXT.getOrDefault(from, Set.of()).contains(to);
    }

    /** Which role may move an order INTO the given status. */
    public static Set<String> rolesAllowedFor(String to) {
        return switch (to) {
            case "ACCEPTED", "READY" -> Set.of("RESTAURANT");
            case "PICKED_UP", "DELIVERED" -> Set.of("RIDER");
            case "CANCELLED" -> Set.of("CUSTOMER", "ADMIN");
            default -> Set.of();
        };
    }
}