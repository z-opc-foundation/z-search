package com.zifang.z.search.web;

import com.fasterxml.jackson.core.type.TypeReference;
import com.zifang.util.core.lang.StringUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主节点写操作向副本节点（peer）的 HTTP 同步推送。
 *
 * <p>副本不直接对外承担分片路由；它保存完整数据副本，并在写入成功后按相同请求重放。
 * 重放请求带 {@code X-Z-Search-Replicated: 1}，副本节点据此避免再次转发形成环路。
 */
public class ReplicationClient {

    private static final Logger log = LoggerFactory.getLogger(ReplicationClient.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final ObjectMapper mapper;
    private final List<String> peers;
    private final String apiKey;
    private final boolean required;
    private final long timeoutMs;
    private final HttpClient http;

    public ReplicationClient(ObjectMapper mapper, SearchProperties props) {
        this.mapper = mapper;
        this.peers = new ArrayList<>();
        if (props.getReplicaPeers() != null) {
            for (String raw : props.getReplicaPeers()) {
                if (raw == null) {
                    continue;
                }
                for (String part : raw.split(",")) {
                    String p = part.trim();
                    while (p.endsWith("/")) {
                        p = p.substring(0, p.length() - 1);
                    }
                    if (!p.isEmpty() && !peers.contains(p)) {
                        peers.add(p);
                    }
                }
            }
        }
        this.apiKey = StringUtil.trimToEmpty(props.getApiKey());
        this.required = props.isReplicationRequired();
        this.timeoutMs = props.getReplicationTimeoutMs() <= 0 ? 5000L : props.getReplicationTimeoutMs();
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).build();
    }

    public boolean enabled() {
        return !peers.isEmpty();
    }

    public boolean isRequired() {
        return required;
    }

    public List<String> peers() {
        return new ArrayList<>(peers);
    }

    /** 把一次写请求同步推送到所有副本；required=true 时任一失败抛 503。 */
    public void replicate(String method, String pathAndQuery, byte[] body, String contentType) {
        if (peers.isEmpty()) {
            return;
        }
        List<String> failures = new ArrayList<>();
        for (String peer : peers) {
            try {
                String uri = peer + (pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery);
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("X-Z-Search-Replicated", "1");
                if (!apiKey.isEmpty()) {
                    b.header("X-API-Key", apiKey);
                }
                if (body != null && body.length > 0) {
                    b.header("Content-Type", contentType == null || contentType.isBlank()
                            ? "application/json" : contentType);
                    b.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
                } else {
                    b.method(method, HttpRequest.BodyPublishers.noBody());
                }
                HttpResponse<String> resp = http.send(b.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    failures.add(peer + " HTTP " + resp.statusCode());
                }
            } catch (Exception e) {
                failures.add(peer + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            String reason = "复制到副本失败: " + String.join("; ", failures);
            if (required) {
                throw new com.zifang.z.search.core.SearchException(503, "replication_failure", reason);
            }
            log.warn("z-search {} {}", method, pathAndQuery);
            log.warn("z-search {}", reason);
        }
    }

    /** 探测副本节点可达性与基础信息（用于 _cluster/health 与 _cluster/nodes）。 */
    public List<Map<String, Object>> probePeers() {
        List<Map<String, Object>> out = new ArrayList<>();
        long probeTimeout = Math.min(timeoutMs, 1000L);
        for (String peer : peers) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("address", peer);
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(peer + "/"))
                        .timeout(Duration.ofMillis(probeTimeout))
                        .GET();
                if (!apiKey.isEmpty()) {
                    b.header("X-API-Key", apiKey);
                }
                HttpResponse<String> resp = http.send(b.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
                info.put("reachable", ok);
                info.put("status", resp.statusCode());
                if (ok) {
                    try {
                        Map<String, Object> body = mapper.readValue(resp.body(), MAP_TYPE);
                        info.put("name", body.getOrDefault("name", peer));
                        if (body.get("version") != null) {
                            info.put("version", body.get("version"));
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception e) {
                info.put("reachable", false);
                info.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            out.add(info);
        }
        return out;
    }
}
