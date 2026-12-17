package com.zifang.z.search.core.agg;

import com.zifang.z.search.core.index.FieldIndex;
import com.zifang.z.search.core.index.IndexData;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 聚合计算：terms / range / histogram / date_histogram / stats / extended_stats / avg / sum / min / max / value_count / cardinality / top_hits。 */
public final class Aggregations {
    private Aggregations() {
    }

    /** 聚合计分用的文档引用（支持跨索引聚合）。 */
    public static final class DocRef {
        public final IndexData index;
        public final int docId;
        public final float score;

        public DocRef(IndexData index, int docId, float score) {
            this.index = index;
            this.docId = docId;
            this.score = score;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> compute(Map<String, Object> aggDefs, List<DocRef> docs) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (aggDefs == null) {
            return result;
        }
        for (Map.Entry<String, Object> en : aggDefs.entrySet()) {
            if (!(en.getValue() instanceof Map)) {
                continue;
            }
            String name = en.getKey();
            Map<String, Object> spec = (Map<String, Object>) en.getValue();
            Map<String, Object> subAggs = null;
            if (spec.get("aggs") instanceof Map) {
                subAggs = (Map<String, Object>) spec.get("aggs");
            } else if (spec.get("aggregations") instanceof Map) {
                subAggs = (Map<String, Object>) spec.get("aggregations");
            }
            Map<String, Object> res = new LinkedHashMap<>();
            if (spec.get("terms") instanceof Map) {
                res = terms((Map<String, Object>) spec.get("terms"), docs, subAggs);
            } else if (spec.get("range") instanceof Map) {
                res = range((Map<String, Object>) spec.get("range"), docs, subAggs);
            } else if (spec.get("histogram") instanceof Map) {
                res = histogram((Map<String, Object>) spec.get("histogram"), docs, subAggs);
            } else if (spec.get("date_histogram") instanceof Map) {
                res = dateHistogram((Map<String, Object>) spec.get("date_histogram"), docs, subAggs);
            } else if (spec.get("stats") instanceof Map) {
                res = stats(fieldName((Map<String, Object>) spec.get("stats")), docs, false);
            } else if (spec.get("extended_stats") instanceof Map) {
                res = stats(fieldName((Map<String, Object>) spec.get("extended_stats")), docs, true);
            } else if (spec.get("avg") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("avg")), docs, "avg"));
            } else if (spec.get("sum") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("sum")), docs, "sum"));
            } else if (spec.get("min") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("min")), docs, "min"));
            } else if (spec.get("max") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("max")), docs, "max"));
            } else if (spec.get("value_count") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("value_count")), docs, "count"));
            } else if (spec.get("cardinality") instanceof Map) {
                res.put("value", metric(fieldName((Map<String, Object>) spec.get("cardinality")), docs, "cardinality"));
            } else if (spec.get("top_hits") instanceof Map) {
                res = topHits((Map<String, Object>) spec.get("top_hits"), docs);
            } else {
                throw new IllegalArgumentException("不支持的聚合类型: " + name);
            }
            result.put(name, res);
        }
        return result;
    }

    private static String fieldName(Map<String, Object> m) {
        Object f = m.get("field");
        if (f == null) {
            throw new IllegalArgumentException("聚合缺少 field");
        }
        return String.valueOf(f);
    }

    private static List<Object> values(DocRef ref, String field) {
        FieldIndex fi = ref.index.existingFieldIndex(field);
        if (fi == null) {
            return List.of();
        }
        List<Object> vals = fi.valueList(ref.docId);
        return vals == null ? List.of() : vals;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> terms(Map<String, Object> spec, List<DocRef> docs,
                                             Map<String, Object> subAggs) {
        String field = fieldName(spec);
        int size = intVal(spec.get("size"), 10);
        int minDocCount = intVal(spec.get("min_doc_count"), 1);
        boolean hasMissing = spec.containsKey("missing");
        String missingKey = hasMissing ? String.valueOf(spec.get("missing")) : null;
        Map<String, List<DocRef>> buckets = new LinkedHashMap<>();
        Map<String, Integer> order = new HashMap<>();
        for (DocRef d : docs) {
            List<Object> vals = values(d, field);
            if (vals.isEmpty()) {
                if (hasMissing) {
                    buckets.computeIfAbsent(missingKey, k -> new ArrayList<>()).add(d);
                }
                continue;
            }
            Set<String> seenPerDoc = new LinkedHashSet<>();
            for (Object v : vals) {
                String key = String.valueOf(v);
                if (seenPerDoc.add(key)) {
                    buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
                }
            }
        }
        List<Map.Entry<String, List<DocRef>>> entries = new ArrayList<>();
        for (Map.Entry<String, List<DocRef>> e : buckets.entrySet()) {
            if (e.getValue().size() >= minDocCount) {
                entries.add(e);
            }
        }
        String orderBy = "_count";
        boolean asc = false;
        Object ord = spec.get("order");
        if (ord instanceof Map && !((Map<?, ?>) ord).isEmpty()) {
            Map<String, Object> om = castMap(ord);
            orderBy = String.valueOf(om.keySet().iterator().next());
            asc = "asc".equalsIgnoreCase(String.valueOf(om.get(orderBy)));
        } else if (ord instanceof List && !((List<?>) ord).isEmpty() && ((List<?>) ord).get(0) instanceof Map) {
            Map<String, Object> om = castMap(((List<?>) ord).get(0));
            orderBy = String.valueOf(om.keySet().iterator().next());
            asc = "asc".equalsIgnoreCase(String.valueOf(om.get(orderBy)));
        }
        final String ob = orderBy;
        final boolean ascFlag = asc;
        entries.sort((a, b) -> {
            if ("_key".equals(ob)) {
                int cmp;
                if (isNumeric(a.getKey()) && isNumeric(b.getKey())) {
                    cmp = Double.compare(Double.parseDouble(a.getKey()), Double.parseDouble(b.getKey()));
                } else {
                    cmp = a.getKey().compareTo(b.getKey());
                }
                return ascFlag ? cmp : -cmp;
            }
            int cmp = Integer.compare(a.getValue().size(), b.getValue().size());
            if (!ascFlag) {
                cmp = -cmp;
            }
            if (cmp == 0) {
                cmp = a.getKey().compareTo(b.getKey());
            }
            return cmp;
        });
        if (size >= 0 && entries.size() > size) {
            entries = entries.subList(0, size);
        }
        List<Map<String, Object>> outBuckets = new ArrayList<>();
        for (Map.Entry<String, List<DocRef>> e : entries) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("key", convertKey(e.getKey()));
            b.put("doc_count", e.getValue().size());
            if (subAggs != null) {
                Map<String, Object> sub = compute(subAggs, e.getValue());
                for (Map.Entry<String, Object> se : sub.entrySet()) {
                    b.put(se.getKey(), se.getValue());
                }
            }
            outBuckets.add(b);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("doc_count_error_upper_bound", 0);
        res.put("sum_other_doc_count", 0);
        res.put("buckets", outBuckets);
        return res;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> range(Map<String, Object> spec, List<DocRef> docs,
                                             Map<String, Object> subAggs) {
        String field = fieldName(spec);
        List<Map<String, Object>> ranges = new ArrayList<>();
        if (spec.get("ranges") instanceof List) {
            for (Object o : (List<?>) spec.get("ranges")) {
                if (o instanceof Map) {
                    ranges.add(castMap(o));
                }
            }
        }
        List<Map<String, Object>> buckets = new ArrayList<>();
        for (Map<String, Object> r : ranges) {
            Double from = r.get("from") == null ? null : toDouble(r.get("from"));
            Double to = r.get("to") == null ? null : toDouble(r.get("to"));
            List<DocRef> matched = new ArrayList<>();
            for (DocRef d : docs) {
                for (Object v : values(d, field)) {
                    if (!(v instanceof Number)) {
                        continue;
                    }
                    double dv = ((Number) v).doubleValue();
                    if (from != null && dv < from) {
                        continue;
                    }
                    if (to != null && dv >= to) {
                        continue;
                    }
                    matched.add(d);
                    break;
                }
            }
            Map<String, Object> b = new LinkedHashMap<>();
            String key = r.get("key") != null ? String.valueOf(r.get("key"))
                    : (from == null ? "*" : trimNum(from)) + "-" + (to == null ? "*" : trimNum(to));
            b.put("key", key);
            if (from != null) {
                b.put("from", from);
            }
            if (to != null) {
                b.put("to", to);
            }
            b.put("doc_count", matched.size());
            if (subAggs != null) {
                b.putAll(compute(subAggs, matched));
            }
            buckets.add(b);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("buckets", buckets);
        return res;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> histogram(Map<String, Object> spec, List<DocRef> docs,
                                                 Map<String, Object> subAggs) {
        String field = fieldName(spec);
        double interval = toDouble(spec.get("interval"));
        if (interval <= 0) {
            throw new IllegalArgumentException("histogram interval 必须大于 0");
        }
        int minDocCount = intVal(spec.get("min_doc_count"), 0);
        Map<Double, List<DocRef>> buckets = new TreeMap<>();
        for (DocRef d : docs) {
            for (Object v : values(d, field)) {
                if (v instanceof Number) {
                    double dv = ((Number) v).doubleValue();
                    double key = Math.floor(dv / interval) * interval;
                    buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
                }
            }
        }
        Map<Double, List<DocRef>> filled = new TreeMap<>();
        if (!buckets.isEmpty() && minDocCount == 0) {
            double min = buckets.keySet().iterator().next();
            double max = ((TreeMap<Double, List<DocRef>>) buckets).lastKey();
            for (double k = min; k <= max + interval / 2; k += interval) {
                double rounded = Math.round(k * 1e6) / 1e6;
                filled.put(rounded, buckets.getOrDefault(rounded, List.of()));
            }
        } else {
            filled.putAll(buckets);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<Double, List<DocRef>> e : filled.entrySet()) {
            if (e.getValue().size() < minDocCount) {
                continue;
            }
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("key", e.getKey());
            b.put("doc_count", e.getValue().size());
            if (subAggs != null) {
                b.putAll(compute(subAggs, e.getValue()));
            }
            out.add(b);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("buckets", out);
        return res;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dateHistogram(Map<String, Object> spec, List<DocRef> docs,
                                                     Map<String, Object> subAggs) {
        String field = fieldName(spec);
        String calendar = spec.get("calendar_interval") == null ? null : String.valueOf(spec.get("calendar_interval"));
        String fixed = spec.get("fixed_interval") == null ? null : String.valueOf(spec.get("fixed_interval"));
        long stepMs;
        String unit;
        if (calendar != null) {
            unit = calendar.toLowerCase();
            stepMs = calendarStepMs(unit);
        } else if (fixed != null) {
            stepMs = parseFixedInterval(fixed);
            unit = fixed.toLowerCase();
        } else {
            throw new IllegalArgumentException("date_histogram 需要 calendar_interval 或 fixed_interval");
        }
        Map<Long, List<DocRef>> buckets = new TreeMap<>();
        for (DocRef d : docs) {
            for (Object v : values(d, field)) {
                if (!(v instanceof Number)) {
                    continue;
                }
                long ms = ((Number) v).longValue();
                long key = bucketStart(ms, unit, stepMs, calendar != null);
                buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<Long> keys = new ArrayList<>(buckets.keySet());
        if (keys.isEmpty()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("buckets", out);
            return res;
        }
        long first = keys.get(0);
        long last = keys.get(keys.size() - 1);
        Long cur = first;
        int guard = 0;
        while (cur != null && cur <= last && guard++ < 100000) {
            List<DocRef> matched = buckets.getOrDefault(cur, List.of());
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("key_as_string", Instant.ofEpochMilli(cur).toString());
            b.put("key", cur);
            b.put("doc_count", matched.size());
            if (subAggs != null) {
                b.putAll(compute(subAggs, matched));
            }
            out.add(b);
            if (calendar != null) {
                cur = nextCalendar(cur, unit);
            } else {
                cur = cur + stepMs;
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("buckets", out);
        return res;
    }

    private static long calendarStepMs(String unit) {
        switch (unit) {
            case "minute":
                return 60_000L;
            case "hour":
                return 3_600_000L;
            case "day":
                return 86_400_000L;
            case "week":
                return 7 * 86_400_000L;
            case "month":
                return 30 * 86_400_000L;
            case "quarter":
                return 90 * 86_400_000L;
            case "year":
                return 365 * 86_400_000L;
            default:
                throw new IllegalArgumentException("不支持的 calendar_interval: " + unit);
        }
    }

    private static long parseFixedInterval(String fixed) {
        String s = fixed.trim().toLowerCase();
        if (s.matches("\\d+")) {
            return Long.parseLong(s);
        }
        if (s.endsWith("ms")) return Long.parseLong(s.substring(0, s.length() - 2));
        if (s.endsWith("s")) return Long.parseLong(s.substring(0, s.length() - 1)) * 1000L;
        if (s.endsWith("m")) return Long.parseLong(s.substring(0, s.length() - 1)) * 60_000L;
        if (s.endsWith("h")) return Long.parseLong(s.substring(0, s.length() - 1)) * 3_600_000L;
        if (s.endsWith("d")) return Long.parseLong(s.substring(0, s.length() - 1)) * 86_400_000L;
        throw new IllegalArgumentException("无法解析 fixed_interval: " + fixed);
    }

    private static long bucketStart(long ms, String unit, long stepMs, boolean calendar) {
        if (!calendar) {
            return Math.floorDiv(ms, stepMs) * stepMs;
        }
        java.time.ZonedDateTime z = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC);
        java.time.ZonedDateTime b;
        switch (unit) {
            case "minute":
                b = z.withSecond(0).withNano(0);
                break;
            case "hour":
                b = z.withMinute(0).withSecond(0).withNano(0);
                break;
            case "day":
                b = z.toLocalDate().atStartOfDay(ZoneOffset.UTC);
                break;
            case "week":
                b = z.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(ZoneOffset.UTC);
                break;
            case "month":
                b = z.toLocalDate().withDayOfMonth(1).atStartOfDay(ZoneOffset.UTC);
                break;
            case "quarter":
                int month = z.getMonthValue();
                int qStart = ((month - 1) / 3) * 3 + 1;
                b = LocalDate.of(z.getYear(), qStart, 1).atStartOfDay(ZoneOffset.UTC);
                break;
            case "year":
                b = LocalDate.of(z.getYear(), 1, 1).atStartOfDay(ZoneOffset.UTC);
                break;
            default:
                throw new IllegalArgumentException("不支持的 calendar_interval: " + unit);
        }
        return b.toInstant().toEpochMilli();
    }

    private static Long nextCalendar(long ms, String unit) {
        java.time.ZonedDateTime z = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC);
        switch (unit) {
            case "minute":
                return z.plusMinutes(1).toInstant().toEpochMilli();
            case "hour":
                return z.plusHours(1).toInstant().toEpochMilli();
            case "day":
                return z.plusDays(1).toInstant().toEpochMilli();
            case "week":
                return z.plusWeeks(1).toInstant().toEpochMilli();
            case "month":
                return z.plusMonths(1).toInstant().toEpochMilli();
            case "quarter":
                return z.plusMonths(3).toInstant().toEpochMilli();
            case "year":
                return z.plusYears(1).toInstant().toEpochMilli();
            default:
                return null;
        }
    }

    private static Map<String, Object> stats(String field, List<DocRef> docs, boolean extended) {
        long count = 0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        double sum = 0;
        double sumSq = 0;
        for (DocRef d : docs) {
            for (Object v : values(d, field)) {
                if (!(v instanceof Number)) {
                    continue;
                }
                double dv = ((Number) v).doubleValue();
                count++;
                sum += dv;
                sumSq += dv * dv;
                if (dv < min) min = dv;
                if (dv > max) max = dv;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count);
        out.put("min", count == 0 ? null : min);
        out.put("max", count == 0 ? null : max);
        out.put("avg", count == 0 ? null : sum / count);
        out.put("sum", sum);
        if (extended) {
            double variance = count == 0 ? 0.0 : (sumSq / count) - Math.pow(sum / count, 2);
            if (variance < 0) variance = 0;
            out.put("sum_of_squares", sumSq);
            out.put("variance", variance);
            out.put("variance_population", variance);
            out.put("variance_sampling", count > 1 ? variance * count / (count - 1) : 0.0);
            out.put("std_deviation", Math.sqrt(variance));
            out.put("std_deviation_population", Math.sqrt(variance));
        }
        return out;
    }

    private static Object metric(String field, List<DocRef> docs, String kind) {
        long count = 0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        double sum = 0;
        Set<String> distinct = new HashSet<>();
        List<Object> numeric = new ArrayList<>();
        for (DocRef d : docs) {
            for (Object v : values(d, field)) {
                count++;
                distinct.add(String.valueOf(v));
                if (v instanceof Number) {
                    double dv = ((Number) v).doubleValue();
                    numeric.add(dv);
                    sum += dv;
                    if (dv < min) min = dv;
                    if (dv > max) max = dv;
                }
            }
        }
        switch (kind) {
            case "count":
                return count;
            case "cardinality":
                return distinct.size();
            case "sum":
                return sum;
            case "avg":
                return count == 0 ? null : sum / count;
            case "min":
                return numeric.isEmpty() ? null : min;
            case "max":
                return numeric.isEmpty() ? null : max;
            default:
                return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> topHits(Map<String, Object> spec, List<DocRef> docs) {
        int size = intVal(spec.get("size"), 3);
        List<Map<String, Object>> hits = new ArrayList<>();
        List<DocRef> sorted = new ArrayList<>(docs);
        sorted.sort((a, b) -> Integer.compare(a.docId, b.docId));
        for (DocRef d : sorted) {
            if (hits.size() >= size) {
                break;
            }
            String id = d.index.getIntToId().get(d.docId);
            if (id == null) {
                continue;
            }
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("_index", d.index.getName());
            h.put("_id", id);
            h.put("_score", d.score);
            h.put("_source", d.index.getDocs().get(id));
            hits.add(h);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        Map<String, Object> total = new LinkedHashMap<>();
        total.put("value", docs.size());
        total.put("relation", "eq");
        res.put("total", total);
        res.put("max_score", null);
        res.put("hits", hits);
        return res;
    }

    private static Object convertKey(String key) {
        if (key == null) {
            return null;
        }
        if (key.matches("-?\\d+")) {
            try {
                return Long.parseLong(key);
            } catch (NumberFormatException ignored) {
            }
        }
        if (key.matches("-?\\d+\\.\\d+")) {
            try {
                return Double.parseDouble(key);
            } catch (NumberFormatException ignored) {
            }
        }
        return key;
    }

    private static boolean isNumeric(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String trimNum(double d) {
        if (d == Math.rint(d)) {
            return Long.toString((long) d);
        }
        return Double.toString(d);
    }

    private static double toDouble(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        return Double.parseDouble(String.valueOf(raw).trim());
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
