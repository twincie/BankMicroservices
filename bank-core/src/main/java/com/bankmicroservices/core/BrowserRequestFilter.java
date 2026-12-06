package com.bankmicroservices.core;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class BrowserRequestFilter extends OncePerRequestFilter {
    private static final int MAX_AUTH_ATTEMPTS = 24;
    private static final int MAX_CLIENTS = 5_000;
    private final Map<String, Integer> authAttempts = new LinkedHashMap<>();
    private long currentMinute;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy",
                "default-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'; object-src 'none'");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");

        String path = request.getServletPath();
        if (!path.startsWith("/assets/")) {
            response.setHeader("Cache-Control", "no-store");
        }
        if ("POST".equals(request.getMethod()) && !"/api/paystack/webhook".equals(path)) {
            // A browser cannot supply this header cross-origin without a permitted CORS preflight.
            if (!"1".equals(request.getHeader("X-Bank-Request"))) {
                reject(response, 403, "Request origin could not be verified.");
                return;
            }
            if (request.getContentLengthLong() > 8192) {
                reject(response, 413, "Request body is too large.");
                return;
            }
            if (("/api/auth/login".equals(path) || "/api/auth/signup".equals(path))
                    && !allowAuthRequest(request.getRemoteAddr())) {
                response.setHeader("Retry-After", "60");
                reject(response, 429, "Too many attempts. Try again in a minute.");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private synchronized boolean allowAuthRequest(String address) {
        long minute = System.currentTimeMillis() / 60_000;
        if (minute != currentMinute) {
            authAttempts.clear();
            currentMinute = minute;
        }
        if (authAttempts.size() >= MAX_CLIENTS && !authAttempts.containsKey(address)) {
            return false;
        }
        return authAttempts.merge(address, 1, (count, one) -> Math.min(count + one, MAX_AUTH_ATTEMPTS + 1))
                <= MAX_AUTH_ATTEMPTS;
    }

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }
}
