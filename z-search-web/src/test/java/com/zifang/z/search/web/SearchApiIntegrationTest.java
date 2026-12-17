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

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = SearchApiIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SearchApiIntegrationTest {

    @SpringBootApplication
    static class TestApplication {
    }

    static final Path DATA_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("z-search-web-it");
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

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return (List<Map<String, Object>>) o;
    }

    private List<String> hitIds(Map<String, Object> resp) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> h : castList(cast(resp.get("hits")).get("hits"))) {
            ids.add(String.valueOf(h.get("_id")));
        }
        return ids;
    }

    @SuppressWarnings("unchecked")
    private HttpEntity<Object> json(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    @Test
    @SuppressWarnings("unchecked")
    void restCrudSearchAggHighlightAliasAndErrors() {
        ResponseEntity<Map> root = rest.getForEntity("/", Map.class);
        assertEquals(HttpStatus.OK, root.getStatusCode());
        assertEquals("z-search-node", cast(root.getBody()).get("name"));
        assertTrue(String.valueOf(cast(root.getBody()).get("capabilities")).contains("bm25"));

        // 创建索引（含 mapping/settings）
        Map<String, Object> createBody = map(
                "settings", map("number_of_shards", 1, "synonyms", List.of("quick,fast=>rapid")),
                "mappings", map("properties", map(
                        "title", map("type", "text", "fields", map("keyword", map("type", "keyword"))),
                        "content", map("type", "text", "analyzer", "chinese"),
                        "price", map("type", "double"),
                        "category", map("type", "keyword"),
                        "published", map("type", "date"))));
        ResponseEntity<Map> created = rest.exchange("/articles", HttpMethod.PUT, json(createBody), Map.class);
        assertEquals(HttpStatus.OK, created.getStatusCode());
        assertEquals(true, created.getBody().get("acknowledged"));

        // 重复创建 -> 400
        ResponseEntity<Map> dup = rest.exchange("/articles", HttpMethod.PUT, json(map()), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, dup.getStatusCode());
        assertEquals("resource_already_exists_exception", cast(cast(dup.getBody()).get("error")).get("type"));

        // HEAD 存在
        ResponseEntity<Void> head = rest.exchange("/articles", HttpMethod.HEAD, null, Void.class);
        assertEquals(HttpStatus.OK, head.getStatusCode());

        // 写入文档
        ResponseEntity<Map> put1 = rest.exchange("/articles/_doc/1", HttpMethod.PUT,
                json(map("title", "Quick brown fox", "content", "上海是中国最大的城市", "price", 10.5,
                        "category", "books", "published", "2024-01-15")), Map.class);
        assertEquals(HttpStatus.CREATED, put1.getStatusCode());
        assertEquals("created", put1.getBody().get("result"));
        assertEquals("created", rest.exchange("/articles/_doc/2", HttpMethod.PUT,
                json(map("title", "Quick red fox", "content", "北京是中国的首都", "price", 20.0,
                        "category", "books", "published", "2024-02-20")), Map.class).getBody().get("result"));
        assertEquals("created", rest.exchange("/articles/_doc/3", HttpMethod.PUT,
                json(map("title", "Slow turtle", "content", "中国的美食很多", "price", 30.0,
                        "category", "food", "published", "2024-03-05")), Map.class).getBody().get("result"));

        // 自动 ID + GET + update + delete
        ResponseEntity<Map> auto = rest.postForEntity("/articles/_doc", json(map("title", "Auto doc", "category", "auto")), Map.class);
        assertEquals(HttpStatus.CREATED, auto.getStatusCode());
        String autoId = String.valueOf(auto.getBody().get("_id"));
        assertFalse(autoId.isBlank());
        ResponseEntity<Map> got = rest.getForEntity("/articles/_doc/" + autoId, Map.class);
        assertEquals(HttpStatus.OK, got.getStatusCode());
        assertEquals("Auto doc", cast(got.getBody().get("_source")).get("title"));
        ResponseEntity<Map> upd = rest.postForEntity("/articles/_update/" + autoId,
                json(map("doc", map("title", "Auto doc updated"))), Map.class);
        assertEquals(HttpStatus.OK, upd.getStatusCode());
        assertEquals("updated", upd.getBody().get("result"));
        ResponseEntity<Map> del = rest.exchange("/articles/_doc/" + autoId, HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.OK, del.getStatusCode());
        assertEquals("deleted", del.getBody().get("result"));
        ResponseEntity<Map> missingDel = rest.exchange("/articles/_doc/does-not-exist", HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.NOT_FOUND, missingDel.getStatusCode());
        assertEquals("not_found", missingDel.getBody().get("result"));
        assertEquals(HttpStatus.NOT_FOUND, rest.getForEntity("/articles/_doc/does-not-exist", Map.class).getStatusCode());
        ResponseEntity<Map> upsert = rest.postForEntity("/articles/_update/99",
                json(map("doc", map("title", "Upserted", "category", "auto"), "doc_as_upsert", true)), Map.class);
        assertEquals(HttpStatus.OK, upsert.getStatusCode());
        assertEquals("created", upsert.getBody().get("result"));
        assertEquals(HttpStatus.NOT_FOUND, rest.postForEntity("/articles/_update/no-such",
                json(map("doc", map("title", "x"))), Map.class).getStatusCode());

        // bulk（NDJSON）
        String ndjson = ""
                + "{\"index\":{\"_index\":\"articles\",\"_id\":\"10\"}}\n{\"title\":\"Bulk one\",\"category\":\"bulk\",\"price\":1}\n"
                + "{\"create\":{\"_index\":\"articles\",\"_id\":\"11\"}}\n{\"title\":\"Bulk two\",\"category\":\"bulk\",\"price\":2}\n"
                + "{\"update\":{\"_index\":\"articles\",\"_id\":\"10\"}}\n{\"doc\":{\"title\":\"Bulk one updated\"}}\n"
                + "{\"delete\":{\"_index\":\"articles\",\"_id\":\"11\"}}\n";
        HttpHeaders ndHeaders = new HttpHeaders();
        ndHeaders.setContentType(MediaType.parseMediaType("application/x-ndjson"));
        ResponseEntity<Map> bulk = rest.postForEntity("/_bulk", new HttpEntity<>(ndjson, ndHeaders), Map.class);
        assertEquals(HttpStatus.OK, bulk.getStatusCode());
        assertEquals(false, bulk.getBody().get("errors"));
        assertEquals(4, castList(bulk.getBody().get("items")).size());

        // 检索：match + 高亮 + 聚合 + 排序
        Map<String, Object> searchBody = map(
                "query", map("match", map("title", "fox")),
                "sort", List.of(map("price", map("order", "desc"))),
                "highlight", map("fields", map("title", map("pre_tags", List.of("<b>"), "post_tags", List.of("</b>")))));
        ResponseEntity<Map> search = rest.postForEntity("/articles/_search", json(searchBody), Map.class);
        assertEquals(HttpStatus.OK, search.getStatusCode());
        assertEquals(List.of("2", "1"), hitIds(search.getBody()));
        List<Map<String, Object>> hits = castList(cast(search.getBody().get("hits")).get("hits"));
        assertTrue(String.valueOf(cast(hits.get(0).get("highlight")).get("title")).contains("<b>fox</b>"));
        assertNull(hits.get(0).get("_score"));
        assertNotNull(hits.get(0).get("sort"));

        Map<String, Object> hlBody = map("query", map("match", map("content", "中国")),
                "highlight", map("fields", map("content", map("pre_tags", List.of("<b>"), "post_tags", List.of("</b>")))));
        Map<String, Object> hlResp = rest.postForObject("/articles/_search", json(hlBody), Map.class);
        Map<String, Object> hlHit = castList(cast(hlResp.get("hits")).get("hits")).get(0);
        assertTrue(String.valueOf(cast(hlHit.get("highlight")).get("content")).contains("<b>中国</b>"));

        // q 查询参数 + GET search
        ResponseEntity<Map> qSearch = rest.getForEntity("/articles/_search?q=title:quick AND category:books&size=10", Map.class);
        assertEquals(HttpStatus.OK, qSearch.getStatusCode());
        assertEquals(2, hitIds(qSearch.getBody()).size());
        assertEquals(2L, ((Number) cast(cast(qSearch.getBody().get("hits")).get("total")).get("value")).longValue());

        // 聚合（跨索引接口 /_search）
        Map<String, Object> aggBody = map("size", 0,
                "aggs", map("by_cat", map("terms", map("field", "category"), "aggs", map(
                        "avg_price", map("avg", map("field", "price"))))));
        Map<String, Object> aggResp = rest.postForObject("/articles/_search", json(aggBody), Map.class);
        List<Map<String, Object>> buckets = castList(cast(cast(aggResp.get("aggregations")).get("by_cat")).get("buckets"));
        assertEquals(4, buckets.size());
        Map<String, Object> books = buckets.stream().filter(b -> "books".equals(b.get("key"))).findFirst().orElseThrow();
        assertEquals(2, ((Number) books.get("doc_count")).intValue());
        assertEquals(15.25, ((Number) cast(books.get("avg_price")).get("value")).doubleValue(), 0.001);

        // 同义词
        Map<String, Object> synResp = rest.postForObject("/articles/_search",
                json(map("query", map("match", map("title", "rapid")))), Map.class);
        assertEquals(2, hitIds(synResp).size());

        // count / analyze / _source 参数
        assertEquals(5, ((Number) rest.getForObject("/articles/_count", Map.class).get("count")).intValue());
        Map<String, Object> analyze = rest.postForObject("/articles/_analyze",
                json(map("field", "content", "text", "上海是")), Map.class);
        assertEquals(2, castList(analyze.get("tokens")).size());
        Map<String, Object> noSrc = rest.postForObject("/articles/_search?size=1&_source=false",
                json(map("query", map("match_all", map()))), Map.class);
        assertFalse(castList(cast(noSrc.get("hits")).get("hits")).get(0).containsKey("_source"));

        // 别名
        ResponseEntity<Map> alias = rest.postForEntity("/_aliases",
                json(map("actions", List.of(map("add", map("index", "articles", "alias", "news"))))), Map.class);
        assertEquals(HttpStatus.OK, alias.getStatusCode());
        Map<String, Object> aliasSearch = rest.postForObject("/news/_search",
                json(map("query", map("term", map("category", "books")))), Map.class);
        assertEquals(2, hitIds(aliasSearch).size());
        Map<String, Object> aliases = rest.getForObject("/_aliases", Map.class);
        assertTrue(cast(aliases.get("articles")).containsKey("aliases"));

        // mapping/settings/stats/cat
        Map<String, Object> mapping = rest.getForObject("/articles/_mapping", Map.class);
        assertEquals("text", cast(cast(cast(cast(mapping.get("articles")).get("mappings")).get("properties")).get("title")).get("type"));
        assertNotNull(rest.getForObject("/articles/_mapping/field/title", Map.class));
        Map<String, Object> settings = rest.getForObject("/articles/_settings", Map.class);
        assertNotNull(cast(cast(cast(settings.get("articles")).get("settings")).get("index")).get("number_of_shards"));
        assertNotNull(rest.getForObject("/_cluster/health", Map.class).get("status"));
        assertEquals("green", rest.getForObject("/_cluster/health", Map.class).get("status"));
        assertNotNull(rest.getForObject("/_cluster/stats", Map.class).get("indices"));
        assertNotNull(rest.getForObject("/articles/_stats", Map.class).get("indices"));
        ResponseEntity<List> catJson = rest.getForEntity("/_cat/indices?format=json", List.class);
        assertEquals(HttpStatus.OK, catJson.getStatusCode());
        assertFalse(catJson.getBody().isEmpty());
        ResponseEntity<String> catText = rest.getForEntity("/_cat/indices?v=true", String.class);
        assertTrue(catText.getBody().contains("articles"));

        // delete_by_query
        Map<String, Object> dbq = rest.postForObject("/articles/_delete_by_query",
                json(map("query", map("term", map("category", "bulk")))), Map.class);
        assertEquals(1, ((Number) dbq.get("deleted")).intValue());

        // 错误路径
        ResponseEntity<Map> missingIndex = rest.postForEntity("/no-such-index/_search", json(map()), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, missingIndex.getStatusCode());
        assertEquals("index_not_found_exception", cast(cast(missingIndex.getBody()).get("error")).get("type"));
        ResponseEntity<Map> badName = rest.exchange("/BadName", HttpMethod.PUT, json(map()), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, badName.getStatusCode());
        ResponseEntity<Map> badQuery = rest.postForEntity("/articles/_search", json(map("query", map("range", map("price", map("gte", "abc"))))), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, badQuery.getStatusCode());

        // 删除索引（别名同清理）
        ResponseEntity<Map> deleted = rest.exchange("/articles", HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.OK, deleted.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, rest.exchange("/articles", HttpMethod.DELETE, null, Map.class).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, rest.exchange("/news", HttpMethod.HEAD, null, Void.class).getStatusCode());
    }
}
