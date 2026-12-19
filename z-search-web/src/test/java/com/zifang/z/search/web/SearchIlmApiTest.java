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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        classes = SearchIlmApiTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchIlmApiTest {

    @SpringBootApplication
    static class TestApplication {
    }

    static final Path DATA_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("z-search-ilm-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("z-search.data-dir", () -> DATA_DIR.toString());
        registry.add("z-search.ilm.interval-ms", () -> "0");
    }

    @Autowired
    TestRestTemplate rest;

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

    private Map<String, Object> putPolicy(String name, String phasesJson) {
        // 用 Map 构造避免引入额外 JSON 解析；直接把 phases 以嵌套 Map 传入
        String body = "{\"policy\":{\"phases\":" + phasesJson + "}}";
        HttpHeaders headers = jsonHeaders();
        ResponseEntity<Map> raw = rest.exchange("/_ilm/policy/" + name, HttpMethod.PUT,
                new HttpEntity<>(body, headers), Map.class);
        assertEquals(HttpStatus.OK, raw.getStatusCode(), String.valueOf(raw.getBody()));
        return cast(raw.getBody());
    }

    @Test
    void 策略增删改查与校验() {
        Map<String, Object> ack = putPolicy("p_crud", "{\"delete\":{\"min_age\":\"7d\",\"actions\":{\"delete\":{}}}}");
        assertEquals(Boolean.TRUE, ack.get("acknowledged"));

        ResponseEntity<Map> got = rest.getForEntity("/_ilm/policy/p_crud", Map.class);
        assertEquals(HttpStatus.OK, got.getStatusCode());
        Map<String, Object> entry = cast(cast(got.getBody()).get("p_crud"));
        assertEquals(1, ((Number) entry.get("version")).intValue());
        assertNotNull(entry.get("modified_date"));

        // 覆盖更新版本号递增
        putPolicy("p_crud", "{\"delete\":{\"min_age\":\"14d\",\"actions\":{\"delete\":{}}}}");
        Map<String, Object> entry2 = cast(cast(rest.getForEntity("/_ilm/policy/p_crud", Map.class).getBody()).get("p_crud"));
        assertEquals(2, ((Number) entry2.get("version")).intValue());

        ResponseEntity<Map> list = rest.getForEntity("/_ilm/policy", Map.class);
        assertTrue(cast(list.getBody()).containsKey("p_crud"));

        // 非法策略：未知阶段 / 未知动作 / 缺条件
        ResponseEntity<Map> bad1 = exchange(HttpMethod.PUT, "/_ilm/policy/bad1",
                Map.of("policy", Map.of("phases", Map.of("frozen", Map.of("actions", Map.of("delete", Map.of()))))));
        assertEquals(HttpStatus.BAD_REQUEST, bad1.getStatusCode());
        ResponseEntity<Map> bad2 = exchange(HttpMethod.PUT, "/_ilm/policy/bad2",
                Map.of("policy", Map.of("phases", Map.of("hot",
                        Map.of("actions", Map.of("rollover", Map.of()))))));
        assertEquals(HttpStatus.BAD_REQUEST, bad2.getStatusCode());

        assertEquals(HttpStatus.OK, exchange(HttpMethod.DELETE, "/_ilm/policy/p_crud", null).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, rest.getForEntity("/_ilm/policy/p_crud", Map.class).getStatusCode());
    }

    @Test
    void 按maxDocs滚动并切换别名且不重复滚动() {
        Map<String, Object> createBody = Map.of(
                "aliases", Map.of("roll_logs", Map.of()),
                "mappings", Map.of("properties", Map.of("msg", Map.of("type", "text"))));
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/roll_logs-000001", createBody).getStatusCode());
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/roll_logs-000001/_settings",
                Map.of("index.lifecycle.name", "roll_policy",
                        "index.lifecycle.rollover_alias", "roll_logs")).getStatusCode());
        putPolicy("roll_policy", "{\"hot\":{\"actions\":{\"rollover\":{\"max_docs\":1}}},"
                + "\"delete\":{\"min_age\":\"30d\",\"actions\":{\"delete\":{}}}}");

        assertEquals(HttpStatus.CREATED, rest.exchange("/roll_logs-000001/_doc/1", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "a"), jsonHeaders()), Map.class).getStatusCode());

        // 未满足的 dry_run 不产生新索引
        ResponseEntity<Map> dryNotMet = exchange(HttpMethod.POST, "/roll_logs/_rollover?dry_run=true",
                Map.of("max_docs", 5));
        assertEquals(HttpStatus.OK, dryNotMet.getStatusCode());
        assertEquals(Boolean.FALSE, cast(dryNotMet.getBody()).get("rolled_over"));
        assertEquals(HttpStatus.CREATED, rest.exchange("/roll_logs-000001/_doc/2", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "b"), jsonHeaders()), Map.class).getStatusCode());
        ResponseEntity<Map> dry = exchange(HttpMethod.POST, "/roll_logs/_rollover?dry_run=true",
                Map.of("max_docs", 2));
        assertEquals(Boolean.TRUE, cast(dry.getBody()).get("rolled_over"));
        assertEquals(Boolean.TRUE, cast(dry.getBody()).get("dry_run"));
        assertEquals("roll_logs-000002", cast(dry.getBody()).get("new_index"));
        assertEquals(HttpStatus.NOT_FOUND, rest.exchange("/roll_logs-000002", HttpMethod.HEAD, null, Void.class).getStatusCode());

        // ILM tick 自动滚动
        Map<String, Object> run = cast(exchange(HttpMethod.POST, "/_ilm/run", null).getBody());
        List<?> executed = (List<?>) run.get("executed");
        assertTrue(executed.stream().anyMatch(o -> "rollover".equals(cast(o).get("action"))));
        assertEquals(HttpStatus.OK, rest.exchange("/roll_logs-000002", HttpMethod.HEAD, null, Void.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.exchange("/roll_logs-000001", HttpMethod.HEAD, null, Void.class).getStatusCode());

        ResponseEntity<Map> aliases = rest.getForEntity("/roll_logs-000002/_aliases", Map.class);
        assertTrue(cast(cast(aliases.getBody()).get("roll_logs-000002")).toString().contains("roll_logs"));
        ResponseEntity<Map> oldAliases = rest.getForEntity("/roll_logs-000001/_aliases", Map.class);
        assertFalse(cast(cast(oldAliases.getBody()).get("roll_logs-000001")).toString().contains("roll_logs"));

        // 第二次 tick 不会再次滚动（别名已指向新索引）
        Map<String, Object> run2 = cast(exchange(HttpMethod.POST, "/_ilm/run", null).getBody());
        assertEquals(0, ((Number) run2.get("executed_count")).intValue());
        assertEquals(HttpStatus.NOT_FOUND, rest.exchange("/roll_logs-000003", HttpMethod.HEAD, null, Void.class).getStatusCode());

        // 新索引继承 mapping，旧索引文档仍可查
        ResponseEntity<Map> oldDoc = rest.getForEntity("/roll_logs-000001/_doc/1", Map.class);
        assertEquals(Boolean.TRUE, cast(oldDoc.getBody()).get("found"));
        assertEquals(HttpStatus.CREATED, rest.exchange("/roll_logs-000002/_doc/1", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "new"), jsonHeaders()), Map.class).getStatusCode());
        ResponseEntity<Map> mapping = rest.getForEntity("/roll_logs-000002/_mapping", Map.class);
        assertTrue(cast(mapping.getBody()).toString().contains("msg"));

        // explain
        ResponseEntity<Map> explain = rest.getForEntity("/roll_logs-000002/_ilm/explain", Map.class);
        assertEquals(HttpStatus.OK, explain.getStatusCode());
        Map<String, Object> info = cast(cast(cast(explain.getBody()).get("indices")).get("roll_logs-000002"));
        assertEquals(Boolean.TRUE, info.get("managed"));
        assertEquals("roll_policy", info.get("policy"));
        assertEquals("hot", info.get("phase"));
    }

    @Test
    void warm阶段只读阻断写入且可解除() throws Exception {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("settings", Map.of("index.lifecycle.name", "ro_policy"));
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/ro_idx", create).getStatusCode());
        putPolicy("ro_policy", "{\"warm\":{\"min_age\":\"1ms\",\"actions\":{\"readonly\":{}}},"
                + "\"delete\":{\"min_age\":\"30d\",\"actions\":{\"delete\":{}}}}");
        Thread.sleep(10);
        Map<String, Object> run = cast(exchange(HttpMethod.POST, "/_ilm/run", null).getBody());
        assertTrue(((List<?>) run.get("executed")).stream()
                .anyMatch(o -> "readonly".equals(cast(o).get("action")) && "ro_idx".equals(cast(o).get("index"))));

        ResponseEntity<Map> blocked = rest.exchange("/ro_idx/_doc/1", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "x"), jsonHeaders()), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, blocked.getStatusCode());
        assertEquals("cluster_block_exception", cast(cast(blocked.getBody()).get("error")).get("type"));
        // 检索仍可用
        assertEquals(HttpStatus.OK, rest.getForEntity("/ro_idx/_search", Map.class).getStatusCode());
        // 第二次 tick 不重复执行
        Map<String, Object> run2 = cast(exchange(HttpMethod.POST, "/_ilm/run", null).getBody());
        assertFalse(((List<?>) run2.get("executed")).stream()
                .anyMatch(o -> "ro_idx".equals(cast(o).get("index"))));
        // 解除阻断后可写
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/ro_idx/_settings",
                Map.of("index.blocks.write", false)).getStatusCode());
        assertEquals(HttpStatus.CREATED, rest.exchange("/ro_idx/_doc/1", HttpMethod.PUT,
                new HttpEntity<>(Map.of("msg", "x"), jsonHeaders()), Map.class).getStatusCode());

        ResponseEntity<Map> explain = rest.getForEntity("/ro_idx/_ilm/explain", Map.class);
        assertEquals("warm", cast(cast(cast(explain.getBody()).get("indices")).get("ro_idx")).get("phase"));
    }

    @Test
    void delete阶段删除索引并清理别名() throws Exception {
        assertEquals(HttpStatus.OK, exchange(HttpMethod.PUT, "/del_idx",
                Map.of("aliases", Map.of("del_alias", Map.of()),
                        "settings", Map.of("index.lifecycle.name", "del_policy"))).getStatusCode());
        putPolicy("del_policy", "{\"delete\":{\"min_age\":\"1ms\",\"actions\":{\"delete\":{}}}}");
        Thread.sleep(10);
        Map<String, Object> run = cast(exchange(HttpMethod.POST, "/_ilm/run", null).getBody());
        assertTrue(((List<?>) run.get("executed")).stream()
                .anyMatch(o -> "delete".equals(cast(o).get("action")) && "del_idx".equals(cast(o).get("index"))));
        assertEquals(HttpStatus.NOT_FOUND, rest.exchange("/del_idx", HttpMethod.HEAD, null, Void.class).getStatusCode());
        assertFalse(rest.getForEntity("/_aliases", Map.class).getBody().toString().contains("del_alias"));
    }
}
