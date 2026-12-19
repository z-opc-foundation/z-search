package com.zifang.z.search.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        classes = SearchReplicationApiTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchReplicationApiTest {

    @SpringBootApplication
    static class TestApplication {
    }

    static final Path DATA_DIR;
    static final HttpServer PEER;
    static final int PEER_PORT;
    static final List<Recorded> RECORDS = new CopyOnWriteArrayList<>();

    static final class Recorded {
        final String method;
        final String path;
        final String replicatedHeader;
        final String body;

        Recorded(String method, String path, String replicatedHeader, String body) {
            this.method = method;
            this.path = path;
            this.replicatedHeader = replicatedHeader;
            this.body = body;
        }
    }

    static {
        try {
            DATA_DIR = Files.createTempDirectory("z-search-replication-it");
            PEER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            PEER_PORT = PEER.getAddress().getPort();
            PEER.setExecutor(Executors.newCachedThreadPool());
            PEER.createContext("/", SearchReplicationApiTest::handlePeer);
            PEER.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void handlePeer(HttpExchange ex) throws IOException {
        byte[] in = ex.getRequestBody().readAllBytes();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().toString();
        String replicated = ex.getRequestHeaders().getFirst("X-Z-Search-Replicated");
        RECORDS.add(new Recorded(method, path, replicated, new String(in, StandardCharsets.UTF_8)));
        byte[] out;
        if ("GET".equals(method) && "/".equals(path)) {
            out = "{\"name\":\"peer-node\",\"version\":{\"number\":\"1.0.0\"}}"
                    .getBytes(StandardCharsets.UTF_8);
        } else {
            out = "{\"acknowledged\":true}".getBytes(StandardCharsets.UTF_8);
        }
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    @AfterAll
    static void stopPeer() {
        PEER.stop(0);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("z-search.data-dir", () -> DATA_DIR.toString());
        registry.add("z-search.ilm.interval-ms", () -> "0");
        registry.add("z-search.replica-peers", () -> "http://127.0.0.1:" + PEER_PORT);
        registry.add("z-search.replication-timeout-ms", () -> "2000");
    }

    @Autowired
    TestRestTemplate rest;

    @BeforeEach
    void clearRecords() {
        RECORDS.clear();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body) {
        return rest.exchange(path, method, new HttpEntity<>(body, jsonHeaders()), Map.class);
    }

    private Recorded find(String method, String path) {
        for (Recorded r : RECORDS) {
            if (method.equals(r.method) && path.equals(r.path)) {
                return r;
            }
        }
        return null;
    }

    @Test
    void 写操作同步推到副本且读请求和已复制请求不转发() {
        Map<String, Object> create = Map.of("mappings", Map.of("properties",
                Map.of("msg", Map.of("type", "text"))));
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/rep_orders", create).getStatusCode());
        Recorded created = find("PUT", "/rep_orders");
        assertNotNull(created);
        assertEquals("1", created.replicatedHeader);
        assertTrue(created.body.contains("mappings"));

        assertEquals(HttpStatus.CREATED, rest.exchange("/rep_orders/_doc/1", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "hello"), jsonHeaders()), Map.class).getStatusCode());
        Recorded doc = find("PUT", "/rep_orders/_doc/1");
        assertNotNull(doc);
        assertTrue(doc.body.contains("hello"));

        // 自动生成 ID：副本收到的是用本地 _id 改写的显式 PUT
        ResponseEntity<Map> auto = rest.exchange("/rep_orders/_doc", HttpMethod.POST,
                new HttpEntity<>(Map.of("msg", "auto"), jsonHeaders()), Map.class);
        assertEquals(HttpStatus.CREATED, auto.getStatusCode());
        String id = String.valueOf(cast(auto.getBody()).get("_id"));
        assertNotNull(find("PUT", "/rep_orders/_doc/" + id));

        // bulk 原样转发
        String ndjson = "{\"index\":{\"_index\":\"rep_orders\",\"_id\":\"2\"}}\n{\"msg\":\"bulk\"}\n";
        HttpHeaders bulkHeaders = new HttpHeaders();
        bulkHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> bulk = rest.exchange("/_bulk", HttpMethod.POST,
                new HttpEntity<>(ndjson, bulkHeaders), Map.class);
        assertEquals(HttpStatus.OK, bulk.getStatusCode());
        Recorded bulkRec = find("POST", "/_bulk");
        assertNotNull(bulkRec);
        assertTrue(bulkRec.body.contains("\"bulk\""));

        // 读请求不转发（POST _search 也不转发）
        RECORDS.clear();
        assertEquals(HttpStatus.OK, exchange(HttpMethod.POST, "/rep_orders/_search", Map.of()).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/rep_orders/_doc/1", Map.class).getStatusCode());
        assertTrue(RECORDS.isEmpty(), "只读请求不应转发到副本: " + RECORDS.size());

        // 已带复制头的请求不再二次转发（防环路）
        HttpHeaders copied = jsonHeaders();
        copied.add("X-Z-Search-Replicated", "1");
        assertEquals(HttpStatus.CREATED, rest.exchange("/rep_orders/_doc/3", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "from-peer"), copied), Map.class).getStatusCode());
        assertTrue(find("PUT", "/rep_orders/_doc/3") == null);

        // 集群节点与健康度反映副本可达
        ResponseEntity<Map> nodes = rest.getForEntity("/_cluster/nodes", Map.class);
        assertEquals(2, ((Number) cast(nodes.getBody()).get("number_of_nodes")).intValue());
        assertTrue(nodes.getBody().toString().contains("peer-node"));
        ResponseEntity<Map> health = rest.getForEntity("/_cluster/health", Map.class);
        assertEquals(2, ((Number) cast(health.getBody()).get("number_of_nodes")).intValue());
        assertEquals("green", cast(health.getBody()).get("status"));
    }
}
