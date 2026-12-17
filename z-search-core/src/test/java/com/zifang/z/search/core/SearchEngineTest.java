package com.zifang.z.search.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SearchEngineTest {
    @TempDir
    Path tmp;

    private SearchEngine engine;
    private Path dataDir;

    @BeforeEach
    void setUp() {
        dataDir = tmp.resolve("data");
        engine = new SearchEngine(dataDir);
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private void seedArticles() {
        Map<String, Object> body = map(
                "settings", map("number_of_shards", 1),
                "mappings", map("properties", map(
                        "title", map("type", "text", "fields", map("keyword", map("type", "keyword"))),
                        "content", map("type", "text", "analyzer", "chinese"),
                        "price", map("type", "double"),
                        "stock", map("type", "integer"),
                        "published", map("type", "date"),
                        "category", map("type", "keyword"),
                        "tags", map("type", "keyword")
                )));
        engine.createIndex("articles", body);
        engine.indexDoc("articles", "1", map(
                "title", "Quick brown fox",
                "content", "上海是中国最大的城市",
                "price", 10.5,
                "stock", 5,
                "published", "2024-01-15",
                "category", "books",
                "tags", List.of("a", "b")));
        engine.indexDoc("articles", "2", map(
                "title", "Quick red fox",
                "content", "北京是中国的首都",
                "price", 20.0,
                "stock", 2,
                "published", "2024-02-20",
                "category", "books",
                "tags", List.of("a")));
        engine.indexDoc("articles", "3", map(
                "title", "Slow turtle",
                "content", "中国的美食很多",
                "price", 30.0,
                "stock", 0,
                "published", "2024-03-05",
                "category", "food",
                "tags", List.of("c")));
        engine.refresh("articles");
    }

    private static List<String> hitIds(Map<String, Object> resp) {
        Map<String, Object> hits = cast(resp.get("hits"));
        List<Map<String, Object>> list = castList(hits.get("hits"));
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> h : list) {
            ids.add(String.valueOf(h.get("_id")));
        }
        return ids;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return (List<Map<String, Object>>) o;
    }

    private long totalHits(Map<String, Object> resp) {
        Map<String, Object> hits = cast(resp.get("hits"));
        return ((Number) cast(hits.get("total")).get("value")).longValue();
    }

    private Map<String, Object> search(String index, Object... kv) {
        return engine.search(index, map(kv));
    }

    @Test
    void fullTextQueriesAndScoring() {
        seedArticles();
        Map<String, Object> r = search("articles", "query", map("match", map("title", "quick fox")));
        List<String> ids = hitIds(r);
        assertEquals(2, ids.size());
        assertTrue(ids.containsAll(List.of("1", "2")));
        assertEquals(2L, totalHits(r));
        assertNotNull(cast(r.get("hits")).get("max_score"));

        // AND 要求两词都出现
        r = search("articles", "query", map("match", map("title", map("query", "quick brown", "operator", "AND"))));
        assertEquals(List.of("1"), hitIds(r));

        // 短语：slop 0 不匹配，slop 1 匹配
        r = search("articles", "query", map("match_phrase", map("title", "quick fox")));
        assertEquals(0, hitIds(r).size());
        r = search("articles", "query", map("match_phrase", map("title", map("query", "quick fox", "slop", 1))));
        assertEquals(2, hitIds(r).size());

        // 中文二元分词
        r = search("articles", "query", map("match", map("content", "上海")));
        assertEquals(List.of("1"), hitIds(r));
        r = search("articles", "query", map("match", map("content", "中国")));
        assertEquals(3, hitIds(r).size());
        r = search("articles", "query", map("match_phrase", map("content", "上海是")));
        assertEquals(List.of("1"), hitIds(r));
        r = search("articles", "query", map("match", map("content", "美食")));
        assertEquals(List.of("3"), hitIds(r));

        // fuzzy
        r = search("articles", "query", map("match", map("title", map("query", "quik", "fuzziness", "AUTO"))));
        assertEquals(2, hitIds(r).size());

        // multi_match
        r = search("articles", "query", map("multi_match", map("query", "fox turtle", "fields", List.of("title"))));
        assertEquals(3, hitIds(r).size());
    }

    @Test
    void structuredQueriesBoolRangeSortPaginationHighlight() {
        seedArticles();
        Map<String, Object> boolQuery = map("bool", map(
                "must", List.of(map("match", map("title", "fox"))),
                "filter", List.of(map("term", map("category", "books"))),
                "must_not", List.of(map("range", map("price", map("gt", 15))))));
        Map<String, Object> r = search("articles", "query", boolQuery);
        assertEquals(List.of("1"), hitIds(r));

        assertEquals(2, hitIds(search("articles", "query", map("range", map("price", map("gte", 10, "lte", 20))))).size());
        assertEquals(2, hitIds(search("articles", "query", map("term", map("category", "books")))).size());
        assertEquals(1, hitIds(search("articles", "query", map("terms", map("category", List.of("food"))))).size());
        assertEquals(List.of("1"), hitIds(search("articles", "query", map("term", map("stock", 5)))));
        assertEquals(2, hitIds(search("articles", "query", map("prefix", map("title", "qu")))).size());
        assertEquals(2, hitIds(search("articles", "query", map("wildcard", map("title", "qu*")))).size());
        assertEquals(3, hitIds(search("articles", "query", map("exists", map("field", "tags")))).size());
        assertEquals(List.of("2"), hitIds(search("articles", "query", map("ids", map("values", List.of("2"))))));
        assertEquals(2, hitIds(search("articles", "query", map("range", map("published", map("gte", "2024-02-01"))))).size());

        // sort + 分页
        r = search("articles", "sort", List.of(map("price", map("order", "desc"))), "size", 2);
        Map<String, Object> hits = cast(r.get("hits"));
        List<Map<String, Object>> list = castList(hits.get("hits"));
        assertEquals("3", list.get(0).get("_id"));
        assertEquals("2", list.get(1).get("_id"));
        assertNull(list.get(0).get("_score"));
        assertNull(hits.get("max_score"));
        assertEquals(1, list.get(0).get("sort") instanceof List ? ((List<?>) list.get(0).get("sort")).size() : 0);

        r = search("articles", "sort", "price:asc", "from", 1, "size", 1);
        assertEquals(List.of("2"), hitIds(r));

        // 高亮
        r = search("articles", "query", map("match", map("content", "中国")),
                "highlight", map("fields", map("content", map("pre_tags", List.of("<b>"), "post_tags", List.of("</b>")))));
        Map<String, Object> hit = castList(cast(r.get("hits")).get("hits")).get(0);
        Map<String, Object> hl = cast(hit.get("highlight"));
        assertTrue(String.valueOf(hl.get("content")).contains("<b>中国</b>"), "highlight=" + hl);

        // _source 过滤
        r = search("articles", "query", map("term", map("stock", 5)), "_source", List.of("title", "price"));
        Map<String, Object> src = cast(castList(cast(r.get("hits")).get("hits")).get(0).get("_source"));
        assertEquals(2, src.size());
        assertTrue(src.containsKey("title"));
        assertTrue(src.containsKey("price"));
        assertFalse(src.containsKey("content"));

        r = search("articles", "query", map("match_all", map()), "_source", false);
        Map<String, Object> hitNoSrc = castList(cast(r.get("hits")).get("hits")).get(0);
        assertFalse(hitNoSrc.containsKey("_source"));
    }

    @Test
    void queryStringSyntax() {
        seedArticles();
        assertEquals(2, hitIds(search("articles", "q", "title:quick AND category:books")).size());
        assertEquals(List.of("3"), hitIds(search("articles", "q", "category:food OR price:>25")));
        assertEquals(2, hitIds(search("articles", "q", "title:qu*")).size());
        assertEquals(List.of("1"), hitIds(search("articles", "q", "\"quick brown\"")));
        assertEquals(3, hitIds(search("articles", "q", "category:books OR category:food")).size());
        assertEquals(List.of("1"), hitIds(search("articles", "q", "title:(quick AND brown)")));
    }

    @Test
    void aggregations() {
        seedArticles();
        Map<String, Object> aggs = map(
                "by_cat", map("terms", map("field", "category"), "aggs", map(
                        "avg_price", map("avg", map("field", "price")))),
                "price_ranges", map("range", map("field", "price", "ranges", List.of(
                        map("to", 15), map("from", 15, "to", 25), map("from", 25)))),
                "price_stats", map("stats", map("field", "price")),
                "price_hist", map("histogram", map("field", "price", "interval", 10)),
                "pub_month", map("date_histogram", map("field", "published", "calendar_interval", "month")),
                "cat_count", map("cardinality", map("field", "category")),
                "price_sum", map("sum", map("field", "price")),
                "top", map("top_hits", map("size", 1)));
        Map<String, Object> r = search("articles", "size", 0, "aggs", aggs);
        Map<String, Object> a = cast(r.get("aggregations"));
        List<Map<String, Object>> catBuckets = castList(cast(a.get("by_cat")).get("buckets"));
        assertEquals(2, catBuckets.size());
        Map<String, Object> books = catBuckets.get(0);
        assertEquals("books", books.get("key"));
        assertEquals(2, ((Number) books.get("doc_count")).intValue());
        assertEquals(15.25, ((Number) cast(books.get("avg_price")).get("value")).doubleValue(), 0.001);

        List<Map<String, Object>> ranges = castList(cast(a.get("price_ranges")).get("buckets"));
        assertEquals(1, ((Number) ranges.get(0).get("doc_count")).intValue());
        assertEquals(1, ((Number) ranges.get(1).get("doc_count")).intValue());
        assertEquals(1, ((Number) ranges.get(2).get("doc_count")).intValue());

        Map<String, Object> stats = cast(a.get("price_stats"));
        assertEquals(3, ((Number) stats.get("count")).intValue());
        assertEquals(60.5, ((Number) stats.get("sum")).doubleValue(), 0.001);
        assertEquals(60.5 / 3.0, ((Number) stats.get("avg")).doubleValue(), 0.001);

        List<Map<String, Object>> hist = castList(cast(a.get("price_hist")).get("buckets"));
        assertEquals(3, hist.size());
        assertEquals(10.0, ((Number) hist.get(0).get("key")).doubleValue(), 0.001);
        assertEquals(1, ((Number) hist.get(0).get("doc_count")).intValue());

        List<Map<String, Object>> months = castList(cast(a.get("pub_month")).get("buckets"));
        assertEquals(3, months.size());
        assertTrue(cast(months.get(0)).containsKey("key_as_string"));

        assertEquals(2, ((Number) cast(a.get("cat_count")).get("value")).intValue());
        assertEquals(60.5, ((Number) cast(a.get("price_sum")).get("value")).doubleValue(), 0.001);
        List<Map<String, Object>> topHits = castList(cast(a.get("top")).get("hits"));
        assertEquals(1, topHits.size());
    }

    @Test
    void synonymsAndDynamicMapping() {
        engine.createIndex("syn", map("settings", map("synonyms", List.of("quick,fast=>rapid"))));
        engine.indexDoc("syn", "1", map("text", "fast engine"));
        assertEquals(List.of("1"), hitIds(search("syn", "query", map("match", map("text", "rapid")))));
        assertEquals(List.of("1"), hitIds(search("syn", "query", map("match", map("text", "fast")))));

        engine.indexDoc("dyn", "x1", map(
                "name", "Alice",
                "age", 30,
                "score", 9.5,
                "active", true,
                "meta", map("role", "admin"),
                "created", "2024-05-01"));
        engine.indexDoc("dyn", "x2", map("name", "Bob", "age", 25, "meta", map("role", "user")));
        Map<String, Object> mapping = engine.getMapping("dyn");
        Map<String, Object> dynProps = cast(cast(cast(mapping.get("dyn")).get("mappings")).get("properties"));
        assertTrue(dynProps.containsKey("name"));
        assertEquals("text", cast(dynProps.get("name")).get("type"));
        assertTrue(cast(cast(dynProps.get("name")).get("fields")).containsKey("keyword"));
        assertEquals("long", cast(dynProps.get("age")).get("type"));
        assertEquals("date", cast(dynProps.get("created")).get("type"));
        assertEquals("text", cast(dynProps.get("meta.role")).get("type"));
        assertEquals(List.of("x1"), hitIds(search("dyn", "query", map("match", map("name", "alice")))));
        assertEquals(List.of("x1"), hitIds(search("dyn", "query", map("term", map("name.keyword", "Alice")))));
        assertEquals(List.of("x1"), hitIds(search("dyn", "query", map("range", map("age", map("gte", 28))))));
        assertEquals(List.of("x1"), hitIds(search("dyn", "query", map("match", map("meta.role", "admin")))));
        assertEquals(List.of("x1"), hitIds(search("dyn", "query", map("term", map("meta.role.keyword", "admin")))));
    }

    @Test
    void crudBulkUpdateAliasesPersistence() {
        seedArticles();
        Map<String, Object> upd = engine.updateDoc("articles", "1", map("doc", map("price", 12.5, "extra", "note")));
        assertEquals("updated", upd.get("result"));
        assertEquals(12.5, ((Number) cast(engine.getDoc("articles", "1").get("_source")).get("price")).doubleValue());

        Map<String, Object> upsert = engine.updateDoc("articles", "99", map("doc", map("title", "New doc"), "doc_as_upsert", true));
        assertEquals("created", upsert.get("result"));

        assertEquals("not_found", engine.deleteDoc("articles", "999").get("result"));
        assertEquals("deleted", engine.deleteDoc("articles", "99").get("result"));
        assertThrows(SearchException.class, () -> engine.updateDoc("articles", "99", map("doc", map("x", 1))));

        String ndjson = ""
                + "{\"index\":{\"_index\":\"articles\",\"_id\":\"10\"}}\n{\"title\":\"Bulk one\",\"category\":\"bulk\",\"price\":1}\n"
                + "{\"create\":{\"_index\":\"articles\",\"_id\":\"11\"}}\n{\"title\":\"Bulk two\",\"category\":\"bulk\",\"price\":2}\n"
                + "{\"update\":{\"_index\":\"articles\",\"_id\":\"10\"}}\n{\"doc\":{\"title\":\"Bulk one updated\"}}\n"
                + "{\"delete\":{\"_index\":\"articles\",\"_id\":\"11\"}}\n"
                + "{\"create\":{\"_index\":\"articles\",\"_id\":\"10\"}}\n{\"title\":\"dup\"}\n";
        Map<String, Object> bulk = engine.bulk(ndjson);
        assertEquals(true, bulk.get("errors"));
        assertEquals(5, castList(bulk.get("items")).size());
        assertEquals("updated", cast(cast(castList(bulk.get("items")).get(2).get("update"))).get("result"));

        engine.updateAliases(map("actions", List.of(map("add", map("index", "articles", "alias", "news")))));
        assertTrue(engine.indexExists("news"));
        assertEquals(2, hitIds(search("news", "query", map("term", map("category", "books")))).size());
        assertTrue(cast(engine.getAliases("news").get("articles")).containsKey("aliases"));

        // delete_by_query
        Map<String, Object> del = engine.deleteByQuery("articles", map("term", map("category", "bulk")));
        assertEquals(1, ((Number) del.get("deleted")).intValue());

        // analyze
        Map<String, Object> an = engine.analyze("articles", map("field", "content", "text", "上海是"));
        assertEquals(2, castList(an.get("tokens")).size());
        assertEquals("上海", castList(an.get("tokens")).get(0).get("token"));

        // 错误路径
        assertThrows(SearchException.class, () -> engine.search("missing-index", map()));
        assertThrows(SearchException.class, () -> engine.createIndex("BadName", map()));
        assertThrows(SearchException.class, () -> engine.putMapping("articles", map("properties", map("price", map("type", "keyword")))));

        assertEquals(3L, ((Number) engine.count("articles", map("match_all", map())).get("count")).longValue());

        // 重启恢复
        engine.close();
        engine = new SearchEngine(dataDir);
        assertTrue(engine.indexExists("articles"));
        assertEquals(3L, ((Number) engine.count("articles", map("match_all", map())).get("count")).longValue());
        assertEquals(List.of("1"), hitIds(search("articles", "query", map("match", map("title", "brown")))));
        assertEquals(2, hitIds(search("news", "query", map("term", map("category", "books")))).size());
        Map<String, Object> dynProps = cast(cast(cast(engine.getMapping("articles").get("articles")).get("mappings")).get("properties"));
        assertEquals("double", cast(dynProps.get("price")).get("type"));
        assertEquals("updated", engine.updateDoc("articles", "1", map("doc", map("price", 13.0))).get("result"));

        // 集群信息
        assertEquals("green", engine.clusterHealth().get("status"));
        assertTrue(String.valueOf(engine.info().get("capabilities")).contains("bm25"));
        assertEquals(1, engine.catIndices().size());
        assertTrue(cast(engine.clusterStats().get("indices")).containsKey("docs"));
        assertFalse(engine.deleteIndex("missing"));
        assertTrue(engine.deleteIndex("articles"));
        assertFalse(engine.indexExists("articles"));
        assertFalse(engine.indexExists("news"));
    }
}
