package com.zifang.z.search.core.search;

import com.zifang.z.search.core.SearchEngine;
import com.zifang.z.search.core.SearchException;
import com.zifang.z.search.core.agg.Aggregations;
import com.zifang.z.search.core.index.FieldIndex;
import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.query.EvalContext;
import com.zifang.z.search.core.query.QueryNode;
import com.zifang.z.search.core.query.QueryParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 查询执行：多索引求值 -> 排序 -> 分页 -> 高亮/聚合 -> ES 风格响应。 */
public final class SearchExecutor {
    private SearchExecutor() {
    }

    public static Map<String, Object> execute(SearchEngine engine, String indexExpr, Map<String, Object> request) {
        Map<String, Object> req = request == null ? new LinkedHashMap<>() : request;
        List<String> names = engine.resolveIndices(indexExpr, false);
        long t0 = System.currentTimeMillis();
        int from = intVal(req.get("from"), 0);
        int size = intVal(req.get("size"), 10);
        if (from < 0) {
            throw SearchException.badRequest("from 不能为负");
        }
        if (size < 0) {
            throw SearchException.badRequest("size 不能为负");
        }
        List<SortSpec> sortSpecs = parseSort(req.get("sort"));
        Map<String, Object> highlightCfg = req.get("highlight") instanceof Map
                ? castMap(req.get("highlight")) : null;
        Map<String, Object> aggDefs = null;
        if (req.get("aggs") instanceof Map) {
            aggDefs = castMap(req.get("aggs"));
        } else if (req.get("aggregations") instanceof Map) {
            aggDefs = castMap(req.get("aggregations"));
        }
        Object sourceSpec = req.get("_source");
        Double minScore = req.get("min_score") == null ? null : toDouble(req.get("min_score"));
        boolean trackTotal = !Boolean.FALSE.equals(req.get("track_total_hits"));
        Object queryObj = req.get("query");
        String qString = req.get("q") == null ? null : String.valueOf(req.get("q"));

        List<ScoredDoc> matched = new ArrayList<>();
        List<Aggregations.DocRef> aggRefs = new ArrayList<>();
        int maxWindow = 10000;
        long totalHits = 0;

        for (String name : names) {
            SearchEngine.IndexHolder h = engine.requireHolder(name);
            h.lock.readLock().lock();
            try {
                IndexData data = h.data;
                maxWindow = Math.max(maxWindow, data.maxResultWindow());
                QueryNode node = QueryParser.parse(queryObj != null ? queryObj : qString, data);
                Map<String, Set<String>> terms = new LinkedHashMap<>();
                if (highlightCfg != null) {
                    node.collectTerms(terms, data);
                }
                Map<Integer, Float> scored = node.evaluate(new EvalContext(data));
                for (Map.Entry<Integer, Float> e : scored.entrySet()) {
                    float score = e.getValue();
                    if (minScore != null && score < minScore) {
                        continue;
                    }
                    int docId = e.getKey();
                    String id = data.getIntToId().get(docId);
                    if (id == null) {
                        continue;
                    }
                    Object source = data.getDocs().get(id);
                    ScoredDoc sd = new ScoredDoc();
                    sd.holder = h;
                    sd.data = data;
                    sd.docId = docId;
                    sd.id = id;
                    sd.score = score;
                    sd.source = source;
                    sd.terms = terms;
                    if (!sortSpecs.isEmpty()) {
                        sd.sortValues = new Object[sortSpecs.size()];
                        for (int i = 0; i < sortSpecs.size(); i++) {
                            sd.sortValues[i] = sortValue(sd, sortSpecs.get(i));
                        }
                    }
                    matched.add(sd);
                    aggRefs.add(new Aggregations.DocRef(data, docId, score));
                }
            } finally {
                h.lock.readLock().unlock();
            }
        }
        totalHits = matched.size();
        boolean bypassWindow = Boolean.TRUE.equals(req.get("_scroll_bypass_window"));
        if (!bypassWindow && from + size > maxWindow && size > 0) {
            throw SearchException.badRequest("Result window is too large, from + size must be less than or equal to: ["
                    + maxWindow + "] but was [" + (from + size) + "]. See the scroll api for a more efficient way to request large data sets.");
        }
        boolean hasScoreSort = sortSpecs.isEmpty() || sortSpecs.stream().anyMatch(s -> "_score".equals(s.field));
        matched.sort(comparator(sortSpecs));

        Object searchAfterRaw = req.get("search_after");
        if (searchAfterRaw != null) {
            if (sortSpecs.isEmpty()) {
                throw SearchException.badRequest("search_after 需要显式 sort（建议追加唯一字段作为 tie-breaker）");
            }
            if (!(searchAfterRaw instanceof List)) {
                throw SearchException.badRequest("search_after 必须是数组");
            }
            List<?> searchAfter = (List<?>) searchAfterRaw;
            if (searchAfter.size() != sortSpecs.size()) {
                throw SearchException.badRequest("search_after 长度(" + searchAfter.size()
                        + ")必须等于 sort 字段数(" + sortSpecs.size() + ")");
            }
            List<ScoredDoc> after = new ArrayList<>();
            for (ScoredDoc sd : matched) {
                if (compareSortValues(sd.sortValues, searchAfter, sortSpecs) > 0) {
                    after.add(sd);
                }
            }
            matched = after;
        }

        int pageStart = Math.min(from, matched.size());
        int pageEnd = Math.min(pageStart + size, matched.size());
        List<ScoredDoc> page = matched.subList(pageStart, pageEnd);

        Float maxScore = null;
        if (hasScoreSort) {
            for (ScoredDoc sd : matched) {
                if (maxScore == null || sd.score > maxScore) {
                    maxScore = sd.score;
                }
            }
        }

        List<Map<String, Object>> hitList = new ArrayList<>();
        for (ScoredDoc sd : page) {
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("_index", sd.holder.name);
            hit.put("_type", "_doc");
            hit.put("_id", sd.id);
            hit.put("_score", hasScoreSort ? sd.score : null);
            if (!Boolean.FALSE.equals(sourceSpec)) {
                hit.put("_source", filterSource(sd.source, sourceSpec));
            }
            if (!sortSpecs.isEmpty()) {
                List<Object> sortOut = new ArrayList<>();
                Collections.addAll(sortOut, sd.sortValues);
                hit.put("sort", sortOut);
            }
            if (highlightCfg != null) {
                Map<String, List<String>> hl = Highlighter.highlight(sd.data, sd.id, sd.terms, highlightCfg);
                if (!hl.isEmpty()) {
                    hit.put("highlight", hl);
                }
            }
            hitList.add(hit);
        }

        Map<String, Object> total = new LinkedHashMap<>();
        total.put("value", totalHits);
        total.put("relation", trackTotal ? "eq" : "gte");
        Map<String, Object> hits = new LinkedHashMap<>();
        hits.put("total", total);
        hits.put("max_score", maxScore);
        hits.put("hits", hitList);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("took", System.currentTimeMillis() - t0);
        out.put("timed_out", false);
        Map<String, Object> shards = new LinkedHashMap<>();
        shards.put("total", names.size());
        shards.put("successful", names.size());
        shards.put("skipped", 0);
        shards.put("failed", 0);
        out.put("_shards", shards);
        out.put("hits", hits);
        if (aggDefs != null && !aggDefs.isEmpty()) {
            out.put("aggregations", Aggregations.compute(aggDefs, aggRefs));
        }
        return out;
    }

    private static final class ScoredDoc {
        SearchEngine.IndexHolder holder;
        IndexData data;
        int docId;
        String id;
        float score;
        Object source;
        Map<String, Set<String>> terms;
        Object[] sortValues;
    }

    private static final class SortSpec {
        String field;
        boolean asc;
        boolean missingFirst;
    }

    private static List<SortSpec> parseSort(Object raw) {
        List<SortSpec> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof String) {
            for (String part : String.valueOf(raw).split(",")) {
                String p = part.trim();
                if (!p.isEmpty()) {
                    out.add(parseSortString(p));
                }
            }
        } else if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o instanceof String) {
                    out.add(parseSortString((String) o));
                } else if (o instanceof Map) {
                    parseSortMap(castMap(o), out);
                }
            }
        } else if (raw instanceof Map) {
            parseSortMap(castMap(raw), out);
        }
        return out;
    }

    private static SortSpec parseSortString(String s) {
        SortSpec spec = new SortSpec();
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            spec.field = s.substring(0, colon);
            String order = s.substring(colon + 1).trim();
            spec.asc = !"desc".equalsIgnoreCase(order);
        } else {
            spec.field = s;
            spec.asc = !"_score".equals(s);
        }
        return spec;
    }

    private static void parseSortMap(Map<String, Object> map, List<SortSpec> out) {
        for (Map.Entry<String, Object> e : map.entrySet()) {
            SortSpec spec = new SortSpec();
            spec.field = e.getKey();
            spec.asc = !"_score".equals(spec.field);
            Object v = e.getValue();
            if (v instanceof String) {
                spec.asc = !"desc".equalsIgnoreCase(String.valueOf(v));
            } else if (v instanceof Map) {
                Map<String, Object> m = castMap(v);
                if (m.get("order") != null) {
                    spec.asc = !"desc".equalsIgnoreCase(String.valueOf(m.get("order")));
                }
                if ("_first".equalsIgnoreCase(String.valueOf(m.get("missing")))) {
                    spec.missingFirst = true;
                }
            }
            out.add(spec);
        }
    }

    private static Comparator<ScoredDoc> comparator(List<SortSpec> specs) {
        return (a, b) -> {
            if (specs.isEmpty()) {
                int c = Float.compare(b.score, a.score);
                if (c != 0) {
                    return c;
                }
                c = a.holder.name.compareTo(b.holder.name);
                if (c != 0) {
                    return c;
                }
                return a.id.compareTo(b.id);
            }
            for (int i = 0; i < specs.size(); i++) {
                SortSpec spec = specs.get(i);
                Object va = a.sortValues[i];
                Object vb = b.sortValues[i];
                int c;
                if (va == null && vb == null) {
                    c = 0;
                } else if (va == null) {
                    c = spec.missingFirst ? -1 : 1;
                } else if (vb == null) {
                    c = spec.missingFirst ? 1 : -1;
                } else {
                    c = compareValues(va, vb);
                    if (!spec.asc) {
                        c = -c;
                    }
                }
                if (c != 0) {
                    return c;
                }
            }
            int c = Float.compare(b.score, a.score);
            if (c != 0) {
                return c;
            }
            c = a.holder.name.compareTo(b.holder.name);
            if (c != 0) {
                return c;
            }
            return a.id.compareTo(b.id);
        };
    }

    /** 把文档的排序值与 search_after 游标比较，规则与 comparator 对排序字段的处理一致。 */
    private static int compareSortValues(Object[] va, List<?> vb, List<SortSpec> specs) {
        for (int i = 0; i < specs.size(); i++) {
            SortSpec spec = specs.get(i);
            Object a = va[i];
            Object b = i < vb.size() ? vb.get(i) : null;
            int c;
            if (a == null && b == null) {
                c = 0;
            } else if (a == null) {
                c = spec.missingFirst ? -1 : 1;
            } else if (b == null) {
                c = spec.missingFirst ? 1 : -1;
            } else {
                c = compareValues(a, b);
                if (!spec.asc) {
                    c = -c;
                }
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static Object sortValue(ScoredDoc sd, SortSpec spec) {
        if ("_score".equals(spec.field)) {
            return sd.score;
        }
        if ("_doc".equals(spec.field)) {
            return sd.docId;
        }
        FieldIndex fi = sd.data.existingFieldIndex(spec.field);
        if (fi != null) {
            List<Object> vals = fi.valueList(sd.docId);
            if (vals == null || vals.isEmpty()) {
                return null;
            }
            Object best = vals.get(0);
            for (int i = 1; i < vals.size(); i++) {
                int c = compareValues(vals.get(i), best);
                if (spec.asc ? c < 0 : c > 0) {
                    best = vals.get(i);
                }
            }
            return best;
        }
        Object v = sd.data.getFieldValue(sd.id, spec.field);
        if (v instanceof List) {
            List<?> list = (List<?>) v;
            return list.isEmpty() ? null : list.get(0);
        }
        return v;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareValues(Object a, Object b) {
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : 1) : -1;
        }
        if (a instanceof Number && b instanceof Number) {
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
        }
        if (a instanceof Boolean && b instanceof Boolean) {
            return Boolean.compare((Boolean) a, (Boolean) b);
        }
        if (a.getClass().equals(b.getClass()) && a instanceof Comparable) {
            return ((Comparable) a).compareTo(b);
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    @SuppressWarnings("unchecked")
    private static Object filterSource(Object source, Object spec) {
        if (!(source instanceof Map) || spec == null) {
            return source;
        }
        List<String> includes = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        if (spec instanceof String) {
            for (String p : String.valueOf(spec).split(",")) {
                if (!p.trim().isEmpty()) {
                    includes.add(p.trim());
                }
            }
        } else if (spec instanceof List) {
            for (Object o : (List<?>) spec) {
                if (o != null) {
                    includes.add(String.valueOf(o));
                }
            }
        } else if (spec instanceof Map) {
            Map<String, Object> m = castMap(spec);
            if (m.get("includes") instanceof List) {
                for (Object o : (List<?>) m.get("includes")) {
                    includes.add(String.valueOf(o));
                }
            } else if (m.get("includes") != null) {
                includes.add(String.valueOf(m.get("includes")));
            }
            if (m.get("excludes") instanceof List) {
                for (Object o : (List<?>) m.get("excludes")) {
                    excludes.add(String.valueOf(o));
                }
            } else if (m.get("excludes") != null) {
                excludes.add(String.valueOf(m.get("excludes")));
            }
        } else if (Boolean.TRUE.equals(spec)) {
            return source;
        } else {
            return source;
        }
        if (includes.isEmpty() && excludes.isEmpty()) {
            return source;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (includes.isEmpty()) {
            deepCopyInto((Map<String, Object>) source, out);
        } else {
            for (String inc : includes) {
                Object val = getPath(source, inc);
                if (val != null) {
                    putPath(out, inc, deepCopyValue(val));
                }
            }
        }
        for (String exc : excludes) {
            removePath(out, exc);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void deepCopyInto(Map<String, Object> src, Map<String, Object> target) {
        for (Map.Entry<String, Object> e : src.entrySet()) {
            target.put(e.getKey(), deepCopyValue(e.getValue()));
        }
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopyValue(Object v) {
        if (v instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            deepCopyInto((Map<String, Object>) v, copy);
            return copy;
        }
        if (v instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object o : (List<?>) v) {
                copy.add(deepCopyValue(o));
            }
            return copy;
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private static Object getPath(Object src, String path) {
        Object cur = src;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map)) {
                return null;
            }
            cur = ((Map<String, Object>) cur).get(part);
            if (cur == null) {
                return null;
            }
        }
        return cur;
    }

    @SuppressWarnings("unchecked")
    private static void putPath(Map<String, Object> target, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> cur = target;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = cur.get(parts[i]);
            if (!(next instanceof Map)) {
                next = new LinkedHashMap<String, Object>();
                cur.put(parts[i], next);
            }
            cur = (Map<String, Object>) next;
        }
        cur.put(parts[parts.length - 1], value);
    }

    @SuppressWarnings("unchecked")
    private static void removePath(Map<String, Object> target, String path) {
        String[] parts = path.split("\\.");
        Map<String, Object> cur = target;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = cur.get(parts[i]);
            if (!(next instanceof Map)) {
                return;
            }
            cur = (Map<String, Object>) next;
        }
        cur.remove(parts[parts.length - 1]);
    }

    private static double toDouble(Object o) {
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        return Double.parseDouble(String.valueOf(o));
    }

    private static int intVal(Object raw, int def) {
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        if (raw != null) {
            try {
                return Integer.parseInt(String.valueOf(raw));
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }
}
