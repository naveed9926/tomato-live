package com.naveed.tomato_live.auth;

import com.naveed.tomato_live.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

/** Helper used by controllers: "who is calling, and are they allowed?" */
public final class Auth {
    public static final String ATTR = "auth.user";

    private Auth() {}

    /** Returns the logged-in user. 401 if no token, 403 if role not in the allowed list (empty list = any role). */
    public static CurrentUser require(HttpServletRequest req, String... roles) {
        CurrentUser u = (CurrentUser) req.getAttribute(ATTR);
        if (u == null) throw new ApiException(401, "UNAUTHENTICATED", "Missing bearer token");
        if (roles.length > 0 && !List.of(roles).contains(u.role()))
            throw new ApiException(403, "FORBIDDEN", "Role " + u.role() + " cannot do this");
        return u;
    }
}