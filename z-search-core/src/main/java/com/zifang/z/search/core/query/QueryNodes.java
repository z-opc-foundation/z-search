package com.zifang.z.search.core.query;

import com.zifang.z.search.core.index.FieldIndex;
import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.DateTimes;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.mapping.FieldType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 基础叶子查询：match_all / term / terms / range / prefix / wildcard / regexp / exists / ids。 */
public final class QueryNodes {
    private QueryNodes() {
    }

    public static final class MatchAllNode implements QueryNode {
        private final float boost;

        public MatchAllNode(float boost) {
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            for (Integer d : ctx.allDocIds()) {
                out.put(d, boost);
            }
            return out;
        }
    }

    public static final class IdsNode implements QueryNode {
        private final List<String> ids;
        private final float boost;

        public IdsNode(List<String> ids, float boost) {
            this.ids = ids;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            Map<String, Integer> map = ctx.index().getIdToInt();
            for (String id : ids) {
                Integer d = map.get(id);
                if (d != null) {
                    out.put(d, boost);
                }
            }
            return out;
        }
    }

    public static final class TermNode implements QueryNode {
        final String field;
        final Object value;
        final float boost;

        public TermNode(String field, Object value, float boost) {
            this.field = field;
            this.value = value;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldMapping fm = ctx.index().getMapping().get(field);
            if (fm == null || value == null) {
                return out;
            }
            if (fm.getType() == FieldType.TEXT || fm.getType() == FieldType.KEYWORD) {
                String term = String.valueOf(value);
                FieldIndex fi = ctx.index().existingFieldIndex(field);
                if (fi == null) {
                    return out;
                }
                Map<Integer, List<Integer>> byDoc = fi.getPostings().get(term);
                if (byDoc == null) {
                    if (fm.getType() == FieldType.KEYWORD) {
                        byDoc = fi.getPostings().get(String.valueOf(value));
                    }
                }
                if (byDoc != null) {
                    for (Integer d : byDoc.keySet()) {
                        out.put(d, ctx.bm25(field, term, d) * boost);
                    }
                }
                return out;
            }
            Object target = normalize(fm, value);
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi == null) {
                return out;
            }
            for (Map.Entry<Integer, Object> e : fi.getDocValues().entrySet()) {
                List<Object> vals = valuesOf(e.getValue());
                for (Object v : vals) {
                    if (equalsValue(target, v)) {
                        out.put(e.getKey(), boost);
                        break;
                    }
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            if (value != null) {
                fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>()).add(String.valueOf(value));
            }
        }
    }

    public static final class TermsNode implements QueryNode {
        private final String field;
        private final List<Object> values;
        private final float boost;

        public TermsNode(String field, List<Object> values, float boost) {
            this.field = field;
            this.values = values;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            for (Object v : values) {
                if (v == null) {
                    continue;
                }
                Map<Integer, Float> one = new TermNode(field, v, boost).evaluate(ctx);
                for (Map.Entry<Integer, Float> e : one.entrySet()) {
                    Float prev = out.get(e.getKey());
                    if (prev == null || e.getValue() > prev) {
                        out.put(e.getKey(), e.getValue());
                    }
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            Set<String> set = fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>());
            for (Object v : values) {
                if (v != null) {
                    set.add(String.valueOf(v));
                }
            }
        }
    }

    public static final class RangeNode implements QueryNode {
        private final String field;
        private final Object gte;
        private final Object gt;
        private final Object lte;
        private final Object lt;
        private final float boost;

        public RangeNode(String field, Object gte, Object gt, Object lte, Object lt, float boost) {
            this.field = field;
            this.gte = gte;
            this.gt = gt;
            this.lte = lte;
            this.lt = lt;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldMapping fm = ctx.index().getMapping().get(field);
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fm == null || fi == null) {
                return out;
            }
            Object lowerGte = normalize(fm, gte);
            Object lowerGt = normalize(fm, gt);
            Object upperLte = normalize(fm, lte);
            Object upperLt = normalize(fm, lt);
            for (Map.Entry<Integer, Object> e : fi.getDocValues().entrySet()) {
                for (Object v : valuesOf(e.getValue())) {
                    if (inRange(fm, v, lowerGte, lowerGt, upperLte, upperLt)) {
                        out.put(e.getKey(), boost);
                        break;
                    }
                }
            }
            return out;
        }

        private boolean inRange(FieldMapping fm, Object v, Object lowGte, Object lowGt, Object highLte, Object highLt) {
            if (v == null) {
                return false;
            }
            if (fm.getType().isNumeric() || fm.getType() == FieldType.DATE) {
                double d = ((Number) v).doubleValue();
                if (lowGte != null && d < ((Number) lowGte).doubleValue()) return false;
                if (lowGt != null && d <= ((Number) lowGt).doubleValue()) return false;
                if (highLte != null && d > ((Number) highLte).doubleValue()) return false;
                if (highLt != null && d >= ((Number) highLt).doubleValue()) return false;
                return true;
            }
            @SuppressWarnings("unchecked")
            Comparable<Object> c = (Comparable<Object>) v;
            if (lowGte != null && c.compareTo(lowGte) < 0) return false;
            if (lowGt != null && c.compareTo(lowGt) <= 0) return false;
            if (highLte != null && c.compareTo(highLte) > 0) return false;
            if (highLt != null && c.compareTo(highLt) >= 0) return false;
            return true;
        }

        private Object normalize(FieldMapping fm, Object raw) {
            if (raw == null) {
                return null;
            }
            switch (fm.getType()) {
                case LONG:
                case INTEGER:
                    if (raw instanceof Number) return ((Number) raw).longValue();
                    return Long.parseLong(String.valueOf(raw).trim());
                case DOUBLE:
                case FLOAT:
                    if (raw instanceof Number) return ((Number) raw).doubleValue();
                    return Double.parseDouble(String.valueOf(raw).trim());
                case DATE:
                    return DateTimes.parse(raw, fm.getFormat());
                case BOOLEAN:
                    return Boolean.parseBoolean(String.valueOf(raw));
                default:
                    return String.valueOf(raw);
            }
        }
    }

    public static final class PrefixNode implements QueryNode {
        final String field;
        final String prefix;
        final float boost;

        public PrefixNode(String field, String prefix, float boost) {
            this.field = field;
            this.prefix = prefix;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi == null || prefix == null) {
                return out;
            }
            TreeMap<String, Map<Integer, List<Integer>>> postings = fi.getPostings();
            String[] candidates = prefix.equals(prefix.toLowerCase()) ? new String[]{prefix} : new String[]{prefix, prefix.toLowerCase()};
            Set<String> seenTerms = new LinkedHashSet<>();
            for (String p : candidates) {
                for (Map.Entry<String, Map<Integer, List<Integer>>> e : postings.subMap(p, p + "\uffff").entrySet()) {
                    if (!e.getKey().startsWith(p) || !seenTerms.add(e.getKey())) {
                        continue;
                    }
                    for (Integer d : e.getValue().keySet()) {
                        out.merge(d, ctx.bm25(field, e.getKey(), d) * boost, Float::sum);
                    }
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            FieldIndex fi = index.existingFieldIndex(field);
            if (fi == null || prefix == null) {
                return;
            }
            Set<String> set = fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>());
            for (String term : fi.getPostings().keySet()) {
                if (term.startsWith(prefix)) {
                    set.add(term);
                }
            }
        }
    }

    public static final class PatternNode implements QueryNode {
        private final String field;
        private final String original;
        private final Pattern pattern;
        private final boolean wildcard;
        private final float boost;

        public PatternNode(String field, String pattern, boolean wildcard, float boost) {
            this.field = field;
            this.original = pattern;
            this.wildcard = wildcard;
            this.pattern = Pattern.compile(wildcard ? toRegex(pattern) : pattern, Pattern.DOTALL);
            this.boost = boost;
        }

        public static String toRegex(String wildcard) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < wildcard.length(); i++) {
                char c = wildcard.charAt(i);
                if (c == '*') {
                    sb.append(".*");
                } else if (c == '?') {
                    sb.append('.');
                } else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                    sb.append('\\').append(c);
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi == null) {
                return out;
            }
            for (String term : fi.getPostings().keySet()) {
                if (pattern.matcher(term).matches()) {
                    for (Integer d : fi.getPostings().get(term).keySet()) {
                        out.putIfAbsent(d, boost);
                    }
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            FieldIndex fi = index.existingFieldIndex(field);
            if (fi == null) {
                return;
            }
            Set<String> set = fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>());
            for (String term : fi.getPostings().keySet()) {
                if (pattern.matcher(term).matches()) {
                    set.add(term);
                }
            }
        }
    }

    public static final class ExistsNode implements QueryNode {
        private final String field;
        private final float boost;

        public ExistsNode(String field, float boost) {
            this.field = field;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi != null) {
                for (Integer d : fi.getDocValues().keySet()) {
                    out.put(d, boost);
                }
            }
            // 对象字段或未显式映射的嵌套路径：回退扫描 _source
            FieldMapping fm = ctx.index().getMapping().get(field);
            if (fi == null || (fm != null && fm.getType() == FieldType.OBJECT)) {
                for (Map.Entry<String, Integer> e : ctx.index().getIdToInt().entrySet()) {
                    Object v = ctx.index().getFieldValue(e.getKey(), field);
                    if (v != null) {
                        out.put(e.getValue(), boost);
                    }
                }
            }
            return out;
        }
    }

    // ---------- shared value helpers ----------

    static List<Object> valuesOf(Object stored) {
        if (stored == null) {
            return List.of();
        }
        if (stored instanceof FieldIndex.ValueList) {
            return ((FieldIndex.ValueList) stored).getValues();
        }
        return List.of(stored);
    }

    static Object normalize(FieldMapping fm, Object raw) {
        if (raw == null) {
            return null;
        }
        switch (fm.getType()) {
            case LONG:
            case INTEGER:
                if (raw instanceof Number) return ((Number) raw).longValue();
                if (raw instanceof Boolean) return ((Boolean) raw) ? 1L : 0L;
                return Long.parseLong(String.valueOf(raw).trim());
            case DOUBLE:
            case FLOAT:
                if (raw instanceof Number) return ((Number) raw).doubleValue();
                return Double.parseDouble(String.valueOf(raw).trim());
            case BOOLEAN:
                if (raw instanceof Boolean) return raw;
                String s = String.valueOf(raw).trim().toLowerCase();
                return "true".equals(s) || "1".equals(s);
            case DATE:
                Long ms = DateTimes.parse(raw, fm.getFormat());
                if (ms == null) {
                    throw new IllegalArgumentException("日期无法解析: " + raw);
                }
                return ms;
            default:
                return String.valueOf(raw);
        }
    }

    static boolean equalsValue(Object a, Object b) {
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof Number && b instanceof Number) {
            return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        }
        if (a instanceof Boolean && b instanceof Boolean) {
            return a.equals(b);
        }
        if (a.getClass() != b.getClass() && !(a instanceof String && b instanceof String)) {
            return String.valueOf(a).equals(String.valueOf(b));
        }
        return a.equals(b);
    }

    /** 词典按编辑距离扩展（用于 fuzzy 查询）。 */
    static List<String> fuzzyExpand(FieldIndex fi, String term, int maxEdits) {
        List<String> out = new ArrayList<>();
        if (fi == null || term == null) {
            return out;
        }
        boolean exact = false;
        for (String cand : fi.getPostings().keySet()) {
            if (cand.equals(term)) {
                exact = true;
                out.add(0, cand);
            } else if (maxEdits > 0 && Math.abs(cand.length() - term.length()) <= maxEdits
                    && levenshtein(term, cand) <= maxEdits) {
                out.add(cand);
            }
        }
        if (!exact && out.contains(term)) {
            out.remove(term);
        }
        return out;
    }

    static int levenshtein(String a, String b) {
        int n = a.length();
        int m = b.length();
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[m];
    }

    public static float parseBoost(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).floatValue();
        }
        if (raw != null) {
            try {
                return Float.parseFloat(String.valueOf(raw));
            } catch (NumberFormatException ignored) {
            }
        }
        return 1.0f;
    }

    static <K> Map<K, Float> intersectMaps(List<Map<K, Float>> maps, boolean sumScores) {
        if (maps.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<K, Float> first = maps.get(0);
        Map<K, Float> out = new LinkedHashMap<>();
        for (Map.Entry<K, Float> e : first.entrySet()) {
            float score = e.getValue();
            boolean ok = true;
            for (int i = 1; i < maps.size(); i++) {
                Float s = maps.get(i).get(e.getKey());
                if (s == null) {
                    ok = false;
                    break;
                }
                if (sumScores) {
                    score += s;
                }
            }
            if (ok) {
                out.put(e.getKey(), score);
            }
        }
        return out;
    }

    static Collection<Integer> docIds(IndexData index) {
        return index.getIntToId().keySet();
    }
}
