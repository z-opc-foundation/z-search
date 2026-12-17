package com.zifang.z.search.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 可选 API Key 校验：配置 z-search.api-key 后启用，控制台与健康检查豁免。 */
public class ApiKeyFilter extends OncePerRequestFilter {
    private final byte[] expected;

    public ApiKeyFilter(String apiKey) {
        this.expected = apiKey == null ? new byte[0] : apiKey.trim().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (expected.length == 0 || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        String path = request.getRequestURI();
        if (path.startsWith("/console") || path.startsWith("/actuator/health") || "/favicon.ico".equals(path)) {
            chain.doFilter(request, response);
            return;
        }
        String token = request.getHeader("X-API-Key");
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "ApiKey ", 0, 7)) {
            token = auth.substring(7).trim();
        }
        if (token != null && MessageDigest.isEqual(expected, token.trim().getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":{\"type\":\"security_exception\",\"reason\":\"missing or invalid API key\"},\"status\":401}");
    }
}
