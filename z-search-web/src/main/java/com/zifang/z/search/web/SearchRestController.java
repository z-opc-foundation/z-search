package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchEngine;
import com.zifang.z.search.core.SearchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ES 风格 REST 入口。 */
@RestController
public class SearchRestController {
    private final SearchEngine engine;
    private final ReplicationClient replication;

    public SearchRestController(SearchEngine engine, ReplicationClient replication) {
        this.engine = engine;
        this.replication = replication;
    }

    // ---------------- cluster / cat ----------------

    @GetMapping({"", "/"})
    public Map<String, Object> info() {
        return engine.info();
    }

    @GetMapping({"/_cluster/health", "/_cluster/health/{index}"})
    public Map<String, Object> clusterHealth(@PathVariable(required = false) String index) {
        Map<String, Object> health = engine.clusterHealth();
        if (replication.enabled()) {
            List<Map<String, Object>> peers = replication.probePeers();
            int up = 0;
            for (Map<String, Object> p : peers) {
                if (Boolean.TRUE.equals(p.get("reachable"))) {
                    up++;
                }
            }
            health.put("number_of_nodes", 1 + up);
            health.put("number_of_data_nodes", 1 + up);
            health.put("replication_peers", peers);
            if (up < peers.size()) {
                health.put("status", "yellow");
            }
        }
        return health;
    }

    @GetMapping("/_cluster/nodes")
    public Map<String, Object> clusterNodes() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        Map<String, Object> local = new LinkedHashMap<>();
        local.put("name", "z-search-node");
        local.put("local", true);
        local.put("reachable", true);
        local.put("roles", List.of("master", "data", "ingest"));
        nodes.add(local);
        if (replication.enabled()) {
            for (Map<String, Object> peer : replication.probePeers()) {
                Map<String, Object> n = new LinkedHashMap<>(peer);
                n.put("local", false);
                nodes.add(n);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_name", "z-search");
        out.put("number_of_nodes", nodes.size());
        out.put("nodes", nodes);
        return out;
    }

    @GetMapping("/_cluster/stats")
    public Map<String, Object> clusterStats() {
        return engine.clusterStats();
    }

    @GetMapping({"/_stats", "/{index}/_stats"})
    public Map<String, Object> stats(@PathVariable(required = false) String index) {
        return engine.indexStats(index == null ? "*" : index);
    }

    @GetMapping({"/_cat/indices", "/_cat/indices/{index}"})
    public ResponseEntity<Object> catIndices(@PathVariable(required = false) String index,
                                              @RequestParam(required = false) String format,
                                              @RequestParam(required = false, defaultValue = "false") boolean v) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> allowed = index == null ? null : engine.resolveIndices(index, true);
        for (Map<String, Object> row : engine.catIndices()) {
            if (allowed == null || allowed.contains(String.valueOf(row.get("index")))) {
                rows.add(row);
            }
        }
        if ("json".equalsIgnoreCase(format)) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(rows);
        }
        String[] cols = {"health", "status", "index", "pri", "rep", "docs.count", "docs.deleted",
                "store.size", "field.count", "term.count"};
        StringBuilder sb = new StringBuilder();
        if (v) {
            sb.append(String.join(" ", cols)).append('\n');
        }
        for (Map<String, Object> row : rows) {
            List<String> vals = new ArrayList<>();
            for (String c : cols) {
                vals.add(String.valueOf(row.getOrDefault(c, "")));
            }
            sb.append(String.join(" ", vals)).append('\n');
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(sb.toString());
    }

    // ---------------- snapshot ----------------

    @PutMapping("/_snapshot/{name}")
    public Map<String, Object> createSnapshot(@PathVariable String name,
                                              @RequestParam(required = false) String indices,
                                              @RequestBody(required = false) Map<String, Object> body) {
        String expr = indices;
        if ((expr == null || expr.isBlank()) && body != null && body.get("indices") != null) {
            expr = String.valueOf(body.get("indices"));
        }
        return engine.snapshot(name, expr);
    }

    @GetMapping("/_snapshot")
    public Map<String, Object> listSnapshots() {
        return engine.listSnapshots();
    }

    @GetMapping("/_snapshot/{name}")
    public Map<String, Object> getSnapshot(@PathVariable String name) {
        return engine.getSnapshot(name);
    }

    @PostMapping("/_snapshot/{name}/_restore")
    public Map<String, Object> restoreSnapshot(@PathVariable String name,
                                               @RequestParam(required = false) String indices,
                                               @RequestParam(required = false, defaultValue = "false") boolean overwrite,
                                               @RequestBody(required = false) Map<String, Object> body) {
        String expr = indices;
        boolean ow = overwrite;
        if (body != null) {
            if ((expr == null || expr.isBlank()) && body.get("indices") != null) {
                expr = String.valueOf(body.get("indices"));
            }
            if (body.get("overwrite") != null) {
                ow = Boolean.parseBoolean(String.valueOf(body.get("overwrite")));
            }
        }
        return engine.restoreSnapshot(name, expr, ow);
    }

    @DeleteMapping("/_snapshot/{name}")
    public Map<String, Object> deleteSnapshot(@PathVariable String name) {
        return engine.deleteSnapshot(name);
    }

    // ---------------- index admin ----------------

    @RequestMapping(value = "/{index}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> headIndex(@PathVariable String index) {
        return ResponseEntity.status(engine.indexExists(index) ? HttpStatus.OK : HttpStatus.NOT_FOUND).build();
    }

    @PutMapping("/{index}")
    public Map<String, Object> createIndex(@PathVariable String index,
                                           @RequestBody(required = false) Map<String, Object> body) {
        engine.createIndex(index, body == null ? new LinkedHashMap<>() : body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("acknowledged", true);
        out.put("shards_acknowledged", true);
        out.put("index", index);
        return out;
    }

    @DeleteMapping("/{index}")
    public Map<String, Object> deleteIndex(@PathVariable String index) {
        if (!engine.deleteIndex(index)) {
            throw SearchException.indexNotFound(index);
        }
        return Map.of("acknowledged", true);
    }

    @GetMapping("/{index}/_mapping")
    public Map<String, Object> getMapping(@PathVariable String index) {
        return engine.getMapping(index);
    }

    @GetMapping("/{index}/_mapping/field/{field}")
    public Map<String, Object> getFieldMapping(@PathVariable String index, @PathVariable String field) {
        return engine.getFieldMapping(index, field);
    }

    @PutMapping("/{index}/_mapping")
    public Map<String, Object> putMapping(@PathVariable String index,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return engine.putMapping(index, body == null ? Map.of() : body);
    }

    @PostMapping("/{index}/_mapping")
    public Map<String, Object> postMapping(@PathVariable String index,
                                           @RequestBody(required = false) Map<String, Object> body) {
        return engine.putMapping(index, body == null ? Map.of() : body);
    }

    @GetMapping("/{index}/_settings")
    public Map<String, Object> getSettings(@PathVariable String index) {
        return engine.getSettings(index);
    }

    @PutMapping("/{index}/_settings")
    public Map<String, Object> updateSettings(@PathVariable String index,
                                              @RequestBody(required = false) Map<String, Object> body) {
        return engine.updateSettings(index, body == null ? Map.of() : body);
    }

    // ---------------- document CRUD ----------------

    @GetMapping("/{index}/_doc/{id}")
    public ResponseEntity<Map<String, Object>> getDoc(@PathVariable String index, @PathVariable String id) {
        Map<String, Object> doc = engine.getDoc(index, id);
        boolean found = Boolean.TRUE.equals(doc.get("found"));
        return ResponseEntity.status(found ? HttpStatus.OK : HttpStatus.NOT_FOUND).body(doc);
    }

    @RequestMapping(value = "/{index}/_doc/{id}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> headDoc(@PathVariable String index, @PathVariable String id) {
        boolean found = Boolean.TRUE.equals(engine.getDoc(index, id).get("found"));
        return ResponseEntity.status(found ? HttpStatus.OK : HttpStatus.NOT_FOUND).build();
    }

    @PutMapping("/{index}/_doc/{id}")
    public ResponseEntity<Map<String, Object>> putDoc(@PathVariable String index, @PathVariable String id,
                                                      @RequestBody Map<String, Object> source) {
        return docResponse(engine.indexDoc(index, id, source));
    }

    @PostMapping("/{index}/_doc/{id}")
    public ResponseEntity<Map<String, Object>> postDocWithId(@PathVariable String index, @PathVariable String id,
                                                             @RequestBody Map<String, Object> source) {
        return docResponse(engine.indexDoc(index, id, source));
    }

    @PostMapping("/{index}/_doc")
    public ResponseEntity<Map<String, Object>> postDoc(@PathVariable String index,
                                                       @RequestBody Map<String, Object> source) {
        return docResponse(engine.indexDoc(index, UUID.randomUUID().toString(), source));
    }

    @DeleteMapping("/{index}/_doc/{id}")
    public ResponseEntity<Map<String, Object>> deleteDoc(@PathVariable String index, @PathVariable String id) {
        Map<String, Object> res = engine.deleteDoc(index, id);
        boolean deleted = "deleted".equals(res.get("result"));
        return ResponseEntity.status(deleted ? HttpStatus.OK : HttpStatus.NOT_FOUND).body(res);
    }

    @PostMapping("/{index}/_update/{id}")
    public Map<String, Object> updateDoc(@PathVariable String index, @PathVariable String id,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return engine.updateDoc(index, id, body == null ? Map.of() : body);
    }

    @PostMapping({"/_bulk", "/{index}/_bulk"})
    public Map<String, Object> bulk(@RequestBody String ndjson) {
        if (ndjson == null || ndjson.isBlank()) {
            throw SearchException.badRequest("bulk body 不能为空");
        }
        return engine.bulk(ndjson);
    }

    // ---------------- search / count ----------------

    @RequestMapping(value = {"/_search", "/{index}/_search"}, method = {RequestMethod.GET, RequestMethod.POST})
    public Map<String, Object> search(@PathVariable(required = false) String index,
                                      @RequestBody(required = false) Map<String, Object> body,
                                      @RequestParam MultiValueMap<String, String> params) {
        Map<String, Object> request = buildRequest(body, params);
        String scroll = first(params, "scroll");
        if (scroll == null && body != null && body.get("scroll") != null) {
            scroll = String.valueOf(body.get("scroll"));
        }
        if (scroll != null && !scroll.isBlank()) {
            request.remove("scroll");
            return engine.searchScroll(index == null ? "*" : index, request, scroll);
        }
        return engine.search(index, request);
    }

    @RequestMapping(value = "/_search/scroll", method = {RequestMethod.GET, RequestMethod.POST})
    public Map<String, Object> scroll(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            throw SearchException.badRequest("scroll 请求体不能为空");
        }
        Object id = body.get("scroll_id") != null ? body.get("scroll_id") : body.get("scrollId");
        Object scroll = body.get("scroll");
        return engine.continueScroll(id == null ? null : String.valueOf(id),
                scroll == null ? null : String.valueOf(scroll));
    }

    @DeleteMapping({"/_search/scroll", "/_search/scroll/{scrollId}"})
    public Map<String, Object> clearScroll(@PathVariable(required = false) String scrollId,
                                           @RequestBody(required = false) Map<String, Object> body) {
        String id = scrollId;
        if (id == null && body != null) {
            Object v = body.get("scroll_id") != null ? body.get("scroll_id") : body.get("scrollId");
            id = v == null ? null : String.valueOf(v);
        }
        if (id == null || id.isBlank()) {
            id = "_all";
        }
        return engine.clearScroll(id);
    }

    @RequestMapping(value = {"/_count", "/{index}/_count"}, method = {RequestMethod.GET, RequestMethod.POST})
    public Map<String, Object> count(@PathVariable(required = false) String index,
                                     @RequestBody(required = false) Map<String, Object> body,
                                     @RequestParam MultiValueMap<String, String> params) {
        Object query = null;
        if (body != null && body.get("query") != null) {
            query = body.get("query");
        }
        String q = first(params, "q");
        if (q != null && !q.isBlank()) {
            query = Map.of("query_string", Map.of("query", q));
        }
        if (query == null) {
            query = Map.of("match_all", Map.of());
        }
        return engine.count(index, query);
    }

    @PostMapping({"/_delete_by_query", "/{index}/_delete_by_query"})
    public Map<String, Object> deleteByQuery(@PathVariable(required = false) String index,
                                             @RequestBody(required = false) Map<String, Object> body) {
        Object query = body != null && body.get("query") != null ? body.get("query") : Map.of("match_all", Map.of());
        return engine.deleteByQuery(index == null ? "*" : index, query);
    }

    @RequestMapping(value = {"/_analyze", "/{index}/_analyze"}, method = {RequestMethod.GET, RequestMethod.POST})
    public Map<String, Object> analyze(@PathVariable(required = false) String index,
                                       @RequestBody(required = false) Map<String, Object> body,
                                       @RequestParam MultiValueMap<String, String> params) {
        Map<String, Object> req = body == null ? new LinkedHashMap<>() : new LinkedHashMap<>(body);
        putParam(req, params, "text");
        putParam(req, params, "analyzer");
        putParam(req, params, "field");
        return engine.analyze(index, req);
    }

    // ---------------- aliases / refresh ----------------

    @GetMapping({"/_aliases", "/{index}/_aliases"})
    public Map<String, Object> getAliases(@PathVariable(required = false) String index) {
        return engine.getAliases(index == null ? "_all" : index);
    }

    @PostMapping("/_aliases")
    public Map<String, Object> updateAliases(@RequestBody Map<String, Object> body) {
        return engine.updateAliases(body);
    }

    @PostMapping({"/_refresh", "/{index}/_refresh"})
    public Map<String, Object> refresh(@PathVariable(required = false) String index) {
        return engine.refresh(index == null ? "_all" : index);
    }

    // ---------------- ILM / rollover ----------------

    @PutMapping("/_ilm/policy/{name}")
    public Map<String, Object> putIlmPolicy(@PathVariable String name,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return engine.ilm().putPolicy(name, body);
    }

    @GetMapping("/_ilm/policy")
    public Map<String, Object> listIlmPolicies() {
        return engine.ilm().listPolicies();
    }

    @GetMapping("/_ilm/policy/{name}")
    public Map<String, Object> getIlmPolicy(@PathVariable String name) {
        return engine.ilm().getPolicy(name);
    }

    @DeleteMapping("/_ilm/policy/{name}")
    public Map<String, Object> deleteIlmPolicy(@PathVariable String name) {
        return engine.ilm().deletePolicy(name);
    }

    @PostMapping("/_ilm/run")
    public Map<String, Object> runIlm() {
        return engine.ilm().run();
    }

    @GetMapping("/{index}/_ilm/explain")
    public Map<String, Object> explainIlm(@PathVariable String index) {
        return engine.ilm().explain(index);
    }

    @PostMapping("/{alias}/_rollover")
    public Map<String, Object> rollover(@PathVariable String alias,
                                        @RequestParam(name = "dry_run", required = false, defaultValue = "false") boolean dryRun,
                                        @RequestBody(required = false) Map<String, Object> body) {
        return engine.rollover(alias, null, dryRun, extractRolloverConditions(body));
    }

    @PostMapping("/{alias}/_rollover/{newIndex}")
    public Map<String, Object> rolloverTo(@PathVariable String alias, @PathVariable String newIndex,
                                          @RequestParam(name = "dry_run", required = false, defaultValue = "false") boolean dryRun,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return engine.rollover(alias, newIndex, dryRun, extractRolloverConditions(body));
    }

    private static Map<String, Object> extractRolloverConditions(Map<String, Object> body) {
        if (body == null) {
            return Map.of();
        }
        if (body.get("conditions") instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) body.get("conditions")).entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return body;
    }

    // ---------------- helpers ----------------

    private static ResponseEntity<Map<String, Object>> docResponse(Map<String, Object> res) {
        HttpStatus status = "created".equals(res.get("result")) ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(res);
    }

    private static Map<String, Object> buildRequest(Map<String, Object> body, MultiValueMap<String, String> params) {
        Map<String, Object> req = body == null ? new LinkedHashMap<>() : new LinkedHashMap<>(body);
        String q = first(params, "q");
        if (q != null && !q.isBlank()) {
            req.remove("query");
            req.put("q", q);
        }
        putInt(req, params, "size");
        putInt(req, params, "from");
        putDouble(req, params, "min_score");
        putParam(req, params, "sort");
        String source = first(params, "_source");
        if (source != null) {
            if ("false".equalsIgnoreCase(source)) {
                req.put("_source", Boolean.FALSE);
            } else if ("true".equalsIgnoreCase(source)) {
                req.put("_source", Boolean.TRUE);
            } else {
                req.put("_source", source);
            }
        }
        String track = first(params, "track_total_hits");
        if (track != null) {
            req.put("track_total_hits", !"false".equalsIgnoreCase(track));
        }
        return req;
    }

    private static String first(MultiValueMap<String, String> params, String key) {
        return params == null ? null : params.getFirst(key);
    }

    private static void putParam(Map<String, Object> req, MultiValueMap<String, String> params, String key) {
        String v = first(params, key);
        if (v != null && !v.isEmpty()) {
            req.put(key, v);
        }
    }

    private static void putDouble(Map<String, Object> req, MultiValueMap<String, String> params, String key) {
        String v = first(params, key);
        if (v != null && !v.isBlank()) {
            try {
                req.put(key, Double.parseDouble(v.trim()));
            } catch (NumberFormatException e) {
                throw SearchException.badRequest(key + " 必须是数字");
            }
        }
    }

    private static void putInt(Map<String, Object> req, MultiValueMap<String, String> params, String key) {
        String v = first(params, key);
        if (v != null && !v.isBlank()) {
            try {
                req.put(key, Integer.parseInt(v.trim()));
            } catch (NumberFormatException e) {
                throw SearchException.badRequest(key + " 必须是整数");
            }
        }
    }
}
