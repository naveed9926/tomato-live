package com.naveed.tomato_live.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Reads the JWT (if any) and stores the user on the request.
 * It does NOT block anonymous calls; controllers decide via Auth.require(...).
 * A token that is present but invalid is rejected here with 401.
 * Browsers' EventSource cannot send headers, so /track also accepts ?token=.
 */
@Component
public class AuthFilter extends OncePerRequestFilter {
    private final JwtService jwt;

    public AuthFilter(JwtService jwt) { this.jwt = jwt; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        String token = null;
        if (header != null && header.startsWith("Bearer ")) token = header.substring(7).trim();
        else if (req.getRequestURI().endsWith("/track") && req.getParameter("token") != null)
            token = req.getParameter("token");

        if (token != null) {
            CurrentUser u = jwt.parse(token);
            if (u == null) {
                res.setStatus(401);
                res.setContentType("application/json");
                res.getWriter().write("{\"error\":{\"code\":\"UNAUTHENTICATED\",\"message\":\"Invalid or expired token\",\"details\":[]}}");
                return;
            }
            req.setAttribute(Auth.ATTR, u);
        }
        chain.doFilter(req, res);
    }
}