package com.zifang.z.search.web;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        classes = SearchSnapshotApiTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchSnapshotApiTest {

    @SpringBootApplication
    static class TestApplication {
    }

    static final Path DATA_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("z-search-snapshot-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("z-search.data-dir", () -> DATA_DIR.toString());
    }

    @Autowired
    TestRestTemplate rest;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    private ResponseEntity<Map> putDoc(String index, String id, Map<String, Object> body) {
        return rest.exchange("/" + index + "/_doc/" + id, HttpMethod.PUT,
                new HttpEntity<>(body, jsonHeaders()), Map.class);
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body) {
        return rest.exchange(path, method, new HttpEntity<>(body, jsonHeaders()), Map.class);
    }

    @Test
    void 创建快照删除索引后恢复并支持列表与清理() throws Exception {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("title", "snapshot demo");
        doc.put("taskId", "snap-1");
        assertEquals(HttpStatus.CREATED, putDoc("snap_orders", "1", doc).getStatusCode());

        ResponseEntity<Map> created = exchange(HttpMethod.PUT, "/_snapshot/backup-1", null);
        assertEquals(HttpStatus.OK, created.getStatusCode());
        assertEquals("backup-1", cast(created.getBody()).get("snapshot"));
        assertEquals(List.of("snap_orders"), cast(created.getBody()).get("indices"));

        ResponseEntity<Map> list = rest.getForEntity("/_snapshot", Map.class);
        assertEquals(HttpStatus.OK, list.getStatusCode());
        assertTrue(String.valueOf(cast(list.getBody()).get("snapshots")).contains("backup-1"));

        assertEquals(HttpStatus.OK, exchange(HttpMethod.DELETE, "/snap_orders", null).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, rest.getForEntity("/snap_orders/_doc/1", Map.class).getStatusCode());

        Map<String, Object> restoreReq = new LinkedHashMap<>();
        restoreReq.put("overwrite", true);
        ResponseEntity<Map> restored = exchange(HttpMethod.POST, "/_snapshot/backup-1/_restore", restoreReq);
        assertEquals(HttpStatus.OK, restored.getStatusCode());
        assertEquals(List.of("snap_orders"), cast(restored.getBody()).get("indices"));

        ResponseEntity<Map> got = rest.getForEntity("/snap_orders/_doc/1", Map.class);
        assertEquals(HttpStatus.OK, got.getStatusCode());
        assertTrue(String.valueOf(cast(got.getBody()).get("_source")).contains("snapshot demo"));

        // 已存在索引默认不允许覆盖
        ResponseEntity<Map> conflict = exchange(HttpMethod.POST, "/_snapshot/backup-1/_restore", null);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());

        ResponseEntity<Map> deleted = exchange(HttpMethod.DELETE, "/_snapshot/backup-1", null);
        assertEquals(HttpStatus.OK, deleted.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND,
                rest.getForEntity("/_snapshot/backup-1", Map.class).getStatusCode());
    }
}
