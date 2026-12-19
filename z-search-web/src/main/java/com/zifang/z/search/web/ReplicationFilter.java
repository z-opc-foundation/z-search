package com.zifang.z.search.web;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.search.core.SearchException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 把成功的写请求同步转发到副本节点。搜索/统计/刷新/快照/ILM 手动执行等只读或本机管理请求不转发。
 */
public class ReplicationFilter extends OncePerRequestFilter {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String AUTO_ID_DOC = "^/[^/]+/_doc$";

    private final ReplicationClient client;
    private final ObjectMapper mapper;

    public ReplicationFilter(ReplicationClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!client.enabled() || !shouldReplicate(request)) {
            chain.doFilter(request, response);
            return;
        }
        ContentCachingRequestWrapper req = new ContentCachingRequestWrapper(request);
        ContentCachingResponseWrapper res = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(req, res);
            if (res.getStatus() >= 200 && res.getStatus() < 300) {
                String method = request.getMethod();
                String targetMethod = method;
                String targetPath = request.getRequestURI();
                if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
                    targetPath += "?" + request.getQueryString();
                }
                // 自动生成 ID 的写入：用响应里的 _id 改成显式 ID 写副本，保证两端 ID 一致
                if ("POST".equalsIgnoreCase(method) && request.getRequestURI().matches(AUTO_ID_DOC)) {
                    try {
                        Map<String, Object> respBody = mapper.readValue(res.getContentAsByteArray(), MAP_TYPE);
                        Object id = respBody.get("_id");
                        if (id != null) {
                            String encoded = URLEncoder.encode(String.valueOf(id), StandardCharsets.UTF_8)
                                    .replace("+", "%20");
                            targetMethod = "PUT";
                            targetPath = request.getRequestURI() + "/" + encoded;
                        }
                    } catch (Exception ignored) {
                    }
                }
                try {
                    client.replicate(targetMethod, targetPath, req.getContentAsByteArray(),
                            request.getContentType());
                } catch (SearchException e) {
                    res.resetBuffer();
                    res.setStatus(e.getStatus());
                    res.setContentType("application/json;charset=UTF-8");
                    res.setCharacterEncoding("UTF-8");
                    String body = "{\"error\":{\"type\":\"" + e.getType() + "\",\"reason\":\""
                            + e.getMessage().replace("\\", "\\\\").replace("\"", "\\\"")
                            + "\"},\"status\":" + e.getStatus() + "}";
                    res.getWriter().write(body);
                }
            }
        } finally {
            res.copyBodyToResponse();
        }
    }

    private static boolean shouldReplicate(HttpServletRequest request) {
        String method = request.getMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method)) {
            return false;
        }
        if (request.getHeader("X-Z-Search-Replicated") != null) {
            return false;
        }
        String uri = request.getRequestURI();
        if (uri.equals("/_ilm/run") || uri.startsWith("/_snapshot")) {
            return false;
        }
        for (String part : uri.split("/")) {
            if ("_search".equals(part) || "_count".equals(part) || "_analyze".equals(part)
                    || "_refresh".equals(part)) {
                return false;
            }
        }
        return true;
    }
}
