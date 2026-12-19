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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        classes = SearchScrollApiTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchScrollApiTest {

    @SpringBootApplication
    static class TestApplication {
    }

    static final Path DATA_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("z-search-scroll-it");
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

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> hits(Map<String, Object> resp) {
        return (List<Map<String, Object>>) cast(resp.get("hits")).get("hits");
    }

    private static List<Integer> seqs(Map<String, Object> resp) {
        List<Integer> out = new ArrayList<>();
        for (Map<String, Object> h : hits(resp)) {
            Map<String, Object> src = cast(h.get("_source"));
            out.add(((Number) src.get("seq")).intValue());
        }
        return out;
    }

    private ResponseEntity<Map<String, Object>> post(String path, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> raw = rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
        return ResponseEntity.status(raw.getStatusCode()).body(cast(raw.getBody()));
    }

    @Test
    void searchAfter按排序游标翻页且scroll能翻完全部() {
        rest.delete("/scroll_items");
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("mappings", Map.of("properties", Map.of("seq", Map.of("type", "integer"))));
        rest.put("/scroll_items", mapping);
        for (int i = 0; i < 25; i++) {
            rest.put("/scroll_items/_doc/" + i, Map.of("seq", i, "text", "row-" + i));
        }
        rest.postForObject("/scroll_items/_refresh", null, Map.class);

        // search_after 翻页
        Map<String, Object> page1Req = new LinkedHashMap<>();
        page1Req.put("size", 10);
        page1Req.put("sort", List.of(Map.of("seq", Map.of("order", "asc"))));
        ResponseEntity<Map<String, Object>> page1 = post("/scroll_items/_search", page1Req);
        assertEquals(HttpStatus.OK, page1.getStatusCode());
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), seqs(page1.getBody()));
        List<?> lastSort = (List<?>) hits(page1.getBody()).get(9).get("sort");
        assertNotNull(lastSort);

        Map<String, Object> page2Req = new LinkedHashMap<>(page1Req);
        page2Req.put("search_after", lastSort);
        ResponseEntity<Map<String, Object>> page2 = post("/scroll_items/_search", page2Req);
        assertEquals(HttpStatus.OK, page2.getStatusCode());
        assertEquals(List.of(10, 11, 12, 13, 14, 15, 16, 17, 18, 19), seqs(page2.getBody()));

        Map<String, Object> page3Req = new LinkedHashMap<>(page1Req);
        page3Req.put("search_after", hits(page2.getBody()).get(9).get("sort"));
        ResponseEntity<Map<String, Object>> page3 = post("/scroll_items/_search", page3Req);
        assertEquals(List.of(20, 21, 22, 23, 24), seqs(page3.getBody()));

        // scroll 翻页
        Map<String, Object> scrollReq = new LinkedHashMap<>();
        scrollReq.put("size", 10);
        scrollReq.put("sort", List.of(Map.of("seq", "asc")));
        ResponseEntity<Map<String, Object>> s1 = post("/scroll_items/_search?scroll=1m", scrollReq);
        assertEquals(HttpStatus.OK, s1.getStatusCode());
        String scrollId = String.valueOf(s1.getBody().get("_scroll_id"));
        assertTrue(scrollId.startsWith("zscroll-"), scrollId);
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), seqs(s1.getBody()));

        int total = hits(s1.getBody()).size();
        String cursor = scrollId;
        for (int round = 0; round < 5; round++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scroll_id", cursor);
            body.put("scroll", "1m");
            ResponseEntity<Map<String, Object>> next = post("/_search/scroll", body);
            assertEquals(HttpStatus.OK, next.getStatusCode());
            List<Map<String, Object>> hs = hits(next.getBody());
            if (hs.isEmpty()) break;
            total += hs.size();
            cursor = String.valueOf(next.getBody().get("_scroll_id"));
        }
        assertEquals(25, total);

        // 清理游标
        Map<String, Object> clearBody = new LinkedHashMap<>();
        clearBody.put("scroll_id", scrollId);
        ResponseEntity<Map> clearedRaw = rest.exchange("/_search/scroll", HttpMethod.DELETE,
                new HttpEntity<>(clearBody), Map.class);
        Map<String, Object> clearedBody = cast(clearedRaw.getBody());
        assertEquals(HttpStatus.OK, clearedRaw.getStatusCode());
        assertEquals(Boolean.TRUE, clearedBody.get("succeeded"));
    }
}
