package com.zifang.z.search.core.query;

import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.mapping.FieldType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** ES 风格 Query DSL 解析器 + 简化 query_string 语法解析。 */
public final class QueryParser {
    private QueryParser() {
    }

    @SuppressWarnings("unchecked")
    public static QueryNode parse(Object raw, IndexData index) {
        if (raw == null) {
            return new QueryNodes.MatchAllNode(1.0f);
        }
        if (raw instanceof String) {
            return parseQueryString((String) raw, null, null, null, false, index);
        }
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException("query 必须是 JSON 对象");
        }
        Map<String, Object> map = (Map<String, Object>) raw;
        if (map.isEmpty()) {
            return new QueryNodes.MatchAllNode(1.0f);
        }
        if (map.size() > 1) {
            List<QueryNode> must = new ArrayList<>();
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if ("boost".equals(e.getKey()) || "minimum_should_match".equals(e.getKey())) {
                    continue;
                }
                Map<String, Object> single = new LinkedHashMap<>();
                single.put(e.getKey(), e.getValue());
                must.add(parse(single, index));
            }
            if (must.isEmpty()) {
                return new QueryNodes.MatchAllNode(1.0f);
            }
            if (must.size() == 1) {
                return must.get(0);
            }
            return new AnalyzedQueries.BoolNode(must, null, null, null, null, 1.0f);
        }
        String type = map.keySet().iterator().next();
        Object body = map.get(type);
        switch (type) {
            case "match_all":
                return new QueryNodes.MatchAllNode(boostOf(body));
            case "match_none":
                return new QueryNodes.TermsNode("_none_", List.of(), 1.0f);
            case "match":
                return parseMatch(body, index, false);
            case "match_phrase":
                return parseMatch(body, index, true);
            case "multi_match":
                return parseMultiMatch(asMap(body, "multi_match"), index);
            case "term":
                return parseTerm(body);
            case "terms":
                return parseTerms(body);
            case "range":
                return parseRange(body);
            case "prefix":
                return parsePrefix(body);
            case "wildcard":
                return parsePattern(body, true);
            case "regexp":
                return parsePattern(body, false);
            case "exists":
                return parseExists(body);
            case "ids":
                return parseIds(asMap(body, "ids"));
            case "bool":
                return parseBool(asMap(body, "bool"), index);
            case "constant_score":
                return parseConstantScore(asMap(body, "constant_score"), index);
            case "query_string":
                return parseQueryStringBody(asMap(body, "query_string"), index, false);
            case "simple_query_string":
                return parseQueryStringBody(asMap(body, "simple_query_string"), index, true);
            case "nested":
                return parse(asMap(body, "nested").get("query"), index);
            default:
                throw new IllegalArgumentException("不支持的查询类型: " + type);
        }
    }

    /** 从查询体解析出单字段名称（仅用于 agg/highlight 等需要字段的场景，其余调用方自己处理）。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> fieldEntry(Object body, String type) {
        Map<String, Object> m = asMap(body, type);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!"boost".equals(e.getKey())) {
                out.put(e.getKey(), e.getValue());
                break;
            }
        }
        return out;
    }

    private static QueryNode parseMatch(Object body, IndexData index, boolean phrase) {
        Map<String, Object> entry = fieldEntry(body, phrase ? "match_phrase" : "match");
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("match 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        Object queryVal = v;
        String operator = "OR";
        String analyzer = null;
        Object msm = null;
        String fuzziness = null;
        float boost = 1.0f;
        int slop = 0;
        if (v instanceof Map) {
            Map<String, Object> m = castMap(v);
            queryVal = m.containsKey("query") ? m.get("query") : m.get("value");
            if (m.get("operator") != null) {
                operator = String.valueOf(m.get("operator"));
            }
            if (m.get("analyzer") != null) {
                analyzer = String.valueOf(m.get("analyzer"));
            }
            if (m.containsKey("minimum_should_match")) {
                msm = m.get("minimum_should_match");
            }
            if (m.get("fuzziness") != null) {
                fuzziness = String.valueOf(m.get("fuzziness"));
            }
            if (m.containsKey("boost")) {
                boost = QueryNodes.parseBoost(m.get("boost"));
            }
            if (m.get("type") != null && "phrase".equalsIgnoreCase(String.valueOf(m.get("type")))) {
                phrase = true;
            }
            if (m.get("slop") != null) {
                slop = ((Number) m.get("slop")).intValue();
            }
        }
        if (queryVal == null) {
            return new QueryNodes.TermsNode(field, List.of(), 1.0f);
        }
        String text = String.valueOf(queryVal);
        if (phrase) {
            return new AnalyzedQueries.PhraseNode(field, text, slop, analyzer, boost);
        }
        return new AnalyzedQueries.MatchNode(field, text, operator, analyzer, msm, fuzziness, boost);
    }

    private static QueryNode parseMultiMatch(Map<String, Object> m, IndexData index) {
        Object q = m.get("query");
        if (q == null) {
            return new QueryNodes.TermsNode("_none_", List.of(), 1.0f);
        }
        String text = String.valueOf(q);
        String type = m.get("type") == null ? "best_fields" : String.valueOf(m.get("type"));
        String operator = m.get("operator") == null ? "OR" : String.valueOf(m.get("operator"));
        String fuzziness = m.get("fuzziness") == null ? null : String.valueOf(m.get("fuzziness"));
        Object msm = m.get("minimum_should_match");
        float boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
        List<String> fields = new ArrayList<>();
        if (m.get("fields") instanceof List) {
            for (Object o : (List<?>) m.get("fields")) {
                fields.add(String.valueOf(o));
            }
        }
        if (fields.isEmpty()) {
            for (Map.Entry<String, FieldMapping> e : index.getMapping().getFields().entrySet()) {
                if (e.getValue().getType() == FieldType.TEXT) {
                    fields.add(e.getKey());
                }
            }
        }
        List<QueryNode> subs = new ArrayList<>();
        for (String spec : fields) {
            String f = spec;
            float fb = 1.0f;
            int caret = spec.lastIndexOf('^');
            if (caret > 0) {
                f = spec.substring(0, caret);
                fb = QueryNodes.parseBoost(spec.substring(caret + 1));
            }
            List<String> expanded = expandField(f, index);
            for (String field : expanded) {
                float totalBoost = fb * boost;
                if ("phrase".equalsIgnoreCase(type) || "phrase_prefix".equalsIgnoreCase(type)) {
                    subs.add(new AnalyzedQueries.PhraseNode(field, text, 0, null, totalBoost));
                } else {
                    subs.add(new AnalyzedQueries.MatchNode(field, text, operator, null, msm, fuzziness, totalBoost));
                }
            }
        }
        boolean sum = "most_fields".equalsIgnoreCase(type) || "cross_fields".equalsIgnoreCase(type);
        return new AnalyzedQueries.MultiMatchNode(subs, sum);
    }

    private static List<String> expandField(String pattern, IndexData index) {
        List<String> out = new ArrayList<>();
        if (pattern.indexOf('*') < 0) {
            out.add(pattern);
            return out;
        }
        String regex = pattern.replace(".", "\\.").replace("*", ".*");
        for (String field : index.getMapping().getFields().keySet()) {
            if (field.matches(regex)) {
                out.add(field);
            }
        }
        return out;
    }

    private static QueryNode parseTerm(Object body) {
        Map<String, Object> entry = fieldEntry(body, "term");
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("term 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        float boost = 1.0f;
        if (v instanceof Map) {
            Map<String, Object> m = castMap(v);
            boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
            v = m.get("value");
        }
        return new QueryNodes.TermNode(field, v, boost);
    }

    private static QueryNode parseTerms(Object body) {
        Map<String, Object> entry = fieldEntry(body, "terms");
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("terms 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        float boost = 1.0f;
        if (v instanceof Map) {
            Map<String, Object> m = castMap(v);
            boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
            v = m.get("value");
        }
        List<Object> values = new ArrayList<>();
        if (v instanceof List) {
            values.addAll((List<?>) v);
        } else if (v != null) {
            values.add(v);
        }
        return new QueryNodes.TermsNode(field, values, boost);
    }

    private static QueryNode parseRange(Object body) {
        Map<String, Object> entry = fieldEntry(body, "range");
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("range 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        if (!(v instanceof Map)) {
            throw new IllegalArgumentException("range 查询体必须是对象");
        }
        Map<String, Object> m = castMap(v);
        float boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
        return new QueryNodes.RangeNode(field, m.get("gte"), m.get("gt"), m.get("lte"), m.get("lt"), boost);
    }

    private static QueryNode parsePrefix(Object body) {
        Map<String, Object> entry = fieldEntry(body, "prefix");
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("prefix 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        float boost = 1.0f;
        if (v instanceof Map) {
            Map<String, Object> m = castMap(v);
            boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
            v = m.containsKey("value") ? m.get("value") : m.get("prefix");
        }
        return new QueryNodes.PrefixNode(field, v == null ? null : String.valueOf(v), boost);
    }

    private static QueryNode parsePattern(Object body, boolean wildcard) {
        String type = wildcard ? "wildcard" : "regexp";
        Map<String, Object> entry = fieldEntry(body, type);
        if (entry.isEmpty()) {
            throw new IllegalArgumentException(type + " 查询缺少字段");
        }
        String field = entry.keySet().iterator().next();
        Object v = entry.values().iterator().next();
        float boost = 1.0f;
        if (v instanceof Map) {
            Map<String, Object> m = castMap(v);
            boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
            v = m.containsKey("value") ? m.get("value") : (wildcard ? m.get("wildcard") : m.get("pattern"));
        }
        return new QueryNodes.PatternNode(field, v == null ? "" : String.valueOf(v), wildcard, boost);
    }

    private static QueryNode parseExists(Object body) {
        String field;
        if (body instanceof Map) {
            field = String.valueOf(castMap(body).get("field"));
        } else {
            field = String.valueOf(body);
        }
        return new QueryNodes.ExistsNode(field, 1.0f);
    }

    private static QueryNode parseIds(Map<String, Object> m) {
        List<String> ids = new ArrayList<>();
        if (m.get("values") instanceof List) {
            for (Object o : (List<?>) m.get("values")) {
                if (o != null) {
                    ids.add(String.valueOf(o));
                }
            }
        }
        return new QueryNodes.IdsNode(ids, 1.0f);
    }

    private static QueryNode parseBool(Map<String, Object> m, IndexData index) {
        List<QueryNode> must = parseClauses(m.get("must"), index);
        List<QueryNode> filter = parseClauses(m.get("filter"), index);
        List<QueryNode> should = parseClauses(m.get("should"), index);
        List<QueryNode> mustNot = parseClauses(m.get("must_not"), index);
        Object msm = m.get("minimum_should_match");
        float boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
        return new AnalyzedQueries.BoolNode(must, filter, should, mustNot, msm, boost);
    }

    private static List<QueryNode> parseClauses(Object raw, IndexData index) {
        List<QueryNode> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (o != null) {
                    out.add(parse(o, index));
                }
            }
        } else if (raw instanceof Map) {
            out.add(parse(raw, index));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static QueryNode parseConstantScore(Map<String, Object> m, IndexData index) {
        Object f = m.get("filter");
        float boost = m.containsKey("boost") ? QueryNodes.parseBoost(m.get("boost")) : 1.0f;
        return new AnalyzedQueries.ConstantScoreNode(parse(f, index), boost);
    }

    private static QueryNode parseQueryStringBody(Map<String, Object> m, IndexData index, boolean simple) {
        String q = m.get("query") == null ? "" : String.valueOf(m.get("query"));
        String defaultField = m.get("default_field") == null ? null : String.valueOf(m.get("default_field"));
        List<String> fields = new ArrayList<>();
        if (m.get("fields") instanceof List) {
            for (Object o : (List<?>) m.get("fields")) {
                fields.add(String.valueOf(o));
            }
        }
        boolean andDefault = "and".equalsIgnoreCase(String.valueOf(m.get("default_operator")));
        return parseQueryString(q, defaultField, fields, null, andDefault, index);
    }

    static QueryNode parseQueryString(String q, String defaultField, List<String> fields,
                                      String analyzer, boolean andDefault, IndexData index) {
        QueryStringParser p = new QueryStringParser(q, defaultField, fields, andDefault, index);
        QueryNode node = p.parseExpression();
        return node;
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static Map<String, Object> asMap(Object body, String type) {
        if (body == null) {
            throw new IllegalArgumentException(type + " 查询缺少查询体");
        }
        if (!(body instanceof Map)) {
            throw new IllegalArgumentException(type + " 查询体必须是对象");
        }
        return castMap(body);
    }

    private static float boostOf(Object body) {
        if (body instanceof Map && ((Map<?, ?>) body).get("boost") != null) {
            return QueryNodes.parseBoost(((Map<?, ?>) body).get("boost"));
        }
        return 1.0f;
    }

    /** 简化版 query_string / Lucene 语法解析器：field:value、引号短语、AND/OR/NOT、括号、通配符、范围比较。 */
    static final class QueryStringParser {
        private final List<String> tokens = new ArrayList<>();
        private final String defaultField;
        private final List<String> defaultFields;
        private final boolean andDefault;
        private final IndexData index;
        private int pos = 0;
        private String groupField;

        QueryStringParser(String query, String defaultField, List<String> fields,
                          boolean andDefault, IndexData index) {
            this.defaultField = defaultField;
            this.defaultFields = fields == null || fields.isEmpty() ? null : fields;
            this.andDefault = andDefault;
            this.index = index;
            tokenize(query == null ? "" : query);
        }

        private void tokenize(String q) {
            int i = 0;
            int n = q.length();
            while (i < n) {
                while (i < n && Character.isWhitespace(q.charAt(i))) {
                    i++;
                }
                if (i >= n) {
                    break;
                }
                char c = q.charAt(i);
                if (c == '(' || c == ')') {
                    tokens.add(String.valueOf(c));
                    i++;
                    continue;
                }
                StringBuilder sb = new StringBuilder();
                while (i < n) {
                    char ch = q.charAt(i);
                    if (Character.isWhitespace(ch) || ch == '(' || ch == ')') {
                        break;
                    }
                    if (ch == '"') {
                        int start = i;
                        i++;
                        while (i < n) {
                            if (q.charAt(i) == '\\' && i + 1 < n) {
                                i += 2;
                                continue;
                            }
                            if (q.charAt(i) == '"') {
                                i++;
                                break;
                            }
                            i++;
                        }
                        sb.append(q, start, i);
                    } else {
                        sb.append(ch);
                        i++;
                    }
                }
                if (sb.length() > 0) {
                    tokens.add(sb.toString());
                }
            }
        }

        private String peek() {
            return pos < tokens.size() ? tokens.get(pos) : null;
        }

        private String next() {
            return pos < tokens.size() ? tokens.get(pos++) : null;
        }

        private boolean isOr(String t) {
            return t != null && ("OR".equalsIgnoreCase(t) || "||".equals(t));
        }

        private boolean isAnd(String t) {
            return t != null && ("AND".equalsIgnoreCase(t) || "&&".equals(t));
        }

        private boolean isNot(String t) {
            return t != null && ("NOT".equalsIgnoreCase(t) || "!".equals(t));
        }

        QueryNode parseExpression() {
            QueryNode node = parseOr();
            return node == null ? new QueryNodes.MatchAllNode(1.0f) : node;
        }

        private QueryNode parseOr() {
            QueryNode first = parseAnd();
            if (first == null) {
                return null;
            }
            List<QueryNode> should = new ArrayList<>();
            should.add(first);
            while (true) {
                String t = peek();
                if (t == null || ")".equals(t)) {
                    break;
                }
                if (isOr(t)) {
                    next();
                    QueryNode r = parseAnd();
                    if (r != null) {
                        should.add(r);
                    }
                } else if (isAnd(t)) {
                    next();
                    QueryNode r = parseAnd();
                    if (r != null) {
                        if (should.size() == 1) {
                            should.set(0, combineAnd(should.get(0), r));
                        } else {
                            should.set(should.size() - 1, combineAnd(should.get(should.size() - 1), r));
                        }
                    }
                } else {
                    QueryNode r = parseAnd();
                    if (r != null) {
                        should.add(r);
                    } else {
                        break;
                    }
                }
            }
            if (should.size() == 1) {
                return should.get(0);
            }
            if (andDefault) {
                return new AnalyzedQueries.BoolNode(should, null, null, null, null, 1.0f);
            }
            return new AnalyzedQueries.BoolNode(null, null, should, null, null, 1.0f);
        }

        private QueryNode combineAnd(QueryNode a, QueryNode b) {
            return new AnalyzedQueries.BoolNode(List.of(a, b), null, null, null, null, 1.0f);
        }

        private QueryNode parseAnd() {
            QueryNode left = parseUnary();
            if (left == null) {
                return null;
            }
            List<QueryNode> must = new ArrayList<>();
            must.add(left);
            while (true) {
                String t = peek();
                if (t == null || ")".equals(t)) {
                    break;
                }
                if (isAnd(t)) {
                    next();
                    QueryNode r = parseUnary();
                    if (r != null) {
                        must.add(r);
                    }
                } else if (isOr(t)) {
                    break;
                } else if (andDefault) {
                    QueryNode r = parseUnary();
                    if (r == null) {
                        break;
                    }
                    must.add(r);
                } else {
                    break;
                }
            }
            if (must.size() == 1) {
                return must.get(0);
            }
            return new AnalyzedQueries.BoolNode(must, null, null, null, null, 1.0f);
        }

        private QueryNode parseUnary() {
            String t = peek();
            if (t == null) {
                return null;
            }
            if ("(".equals(t)) {
                next();
                QueryNode inner = parseOr();
                if (")".equals(peek())) {
                    next();
                }
                return inner;
            }
            if (")".equals(t)) {
                return null;
            }
            if (isNot(t)) {
                next();
                QueryNode child = parseUnary();
                if (child == null) {
                    return null;
                }
                return new AnalyzedQueries.BoolNode(null, null, null, List.of(child), null, 1.0f);
            }
            String raw = next();
            if (raw == null) {
                return null;
            }
            if ("+".equals(raw)) {
                return parseUnary();
            }
            if ("-".equals(raw)) {
                QueryNode child = parseUnary();
                return child == null ? null : new AnalyzedQueries.BoolNode(null, null, null, List.of(child), null, 1.0f);
            }
            if (raw.startsWith("-") && raw.length() > 1 && !raw.matches("-\\d+(\\.\\d+)?")) {
                QueryNode child = parseToken(raw.substring(1));
                return child == null ? null : new AnalyzedQueries.BoolNode(null, null, null, List.of(child), null, 1.0f);
            }
            if (raw.endsWith(":") && "(".equals(peek())) {
                next();
                String saved = groupField;
                groupField = raw.substring(0, raw.length() - 1);
                QueryNode inner = parseOr();
                if (")".equals(peek())) {
                    next();
                }
                groupField = saved;
                return inner;
            }
            if (raw.startsWith("+") && raw.length() > 1) {
                return parseToken(raw.substring(1));
            }
            return parseToken(raw);
        }

        private QueryNode parseToken(String raw) {
            if ("*:*".equals(raw)) {
                return new QueryNodes.MatchAllNode(1.0f);
            }
            float boost = 1.0f;
            String field = null;
            String valueRaw = raw;
            int colon = indexOfColonOutsideQuotes(raw);
            if (colon > 0) {
                field = raw.substring(0, colon);
                valueRaw = raw.substring(colon + 1);
            }
            int caret = valueRaw.lastIndexOf('^');
            if (caret > 0 && !valueRaw.endsWith("^")) {
                String maybe = valueRaw.substring(caret + 1);
                if (maybe.matches("\\d+(\\.\\d+)?")) {
                    boost = QueryNodes.parseBoost(maybe);
                    valueRaw = valueRaw.substring(0, caret);
                }
            }
            boolean quoted = valueRaw.length() >= 2 && valueRaw.startsWith("\"") && valueRaw.endsWith("\"");
            String value = quoted ? unescape(valueRaw.substring(1, valueRaw.length() - 1)) : valueRaw;
            if ((field == null || field.isEmpty()) && groupField != null) {
                field = groupField;
            }
            if (field == null || field.isEmpty()) {
                return defaultQuery(value, quoted, boost);
            }
            if ("_id".equals(field)) {
                return new QueryNodes.IdsNode(List.of(value), boost);
            }
            FieldMapping fm = index.getMapping().get(field);
            if (fm == null) {
                return quoted ? new AnalyzedQueries.PhraseNode(field, value, 0, null, boost)
                        : new AnalyzedQueries.MatchNode(field, value, "OR", null, null, null, boost);
            }
            if (fm.getType() == FieldType.TEXT) {
                if (quoted) {
                    return new AnalyzedQueries.PhraseNode(field, value, 0, null, boost);
                }
                if (value.indexOf('*') >= 0 || value.indexOf('?') >= 0) {
                    return new QueryNodes.PatternNode(field, value, true, boost);
                }
                return new AnalyzedQueries.MatchNode(field, value, andDefault ? "AND" : "OR", null, null, null, boost);
            }
            if (fm.getType() == FieldType.KEYWORD) {
                if (value.indexOf('*') >= 0 || value.indexOf('?') >= 0) {
                    return new QueryNodes.PatternNode(field, value, true, boost);
                }
                return new QueryNodes.TermNode(field, value, boost);
            }
            if (!quoted && (value.startsWith(">=") || value.startsWith("<=") || value.startsWith(">") || value.startsWith("<"))) {
                if (value.startsWith(">=")) {
                    return new QueryNodes.RangeNode(field, value.substring(2), null, null, null, boost);
                }
                if (value.startsWith("<=")) {
                    return new QueryNodes.RangeNode(field, null, null, value.substring(2), null, boost);
                }
                if (value.startsWith(">")) {
                    return new QueryNodes.RangeNode(field, null, value.substring(1), null, null, boost);
                }
                return new QueryNodes.RangeNode(field, null, null, null, value.substring(1), boost);
            }
            return new QueryNodes.TermNode(field, value, boost);
        }

        private QueryNode defaultQuery(String value, boolean quoted, float boost) {
            if (defaultFields != null) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("query", value);
                mm.put("fields", defaultFields);
                mm.put("type", quoted ? "phrase" : "best_fields");
                if (boost != 1.0f) {
                    mm.put("boost", boost);
                }
                return parseMultiMatch(mm, index);
            }
            if (defaultField != null && !defaultField.isEmpty()) {
                FieldMapping fm = index.getMapping().get(defaultField);
                if (fm != null && fm.getType() != FieldType.TEXT) {
                    return new QueryNodes.TermNode(defaultField, value, boost);
                }
                return quoted ? new AnalyzedQueries.PhraseNode(defaultField, value, 0, null, boost)
                        : new AnalyzedQueries.MatchNode(defaultField, value, andDefault ? "AND" : "OR", null, null, null, boost);
            }
            List<String> all = new ArrayList<>();
            for (Map.Entry<String, FieldMapping> e : index.getMapping().getFields().entrySet()) {
                if (e.getValue().getType() == FieldType.TEXT) {
                    all.add(e.getKey());
                }
            }
            if (all.isEmpty()) {
                return new QueryNodes.TermsNode("_none_", List.of(), 1.0f);
            }
            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("query", value);
            mm.put("fields", all);
            mm.put("type", quoted ? "phrase" : "best_fields");
            mm.put("operator", andDefault ? "AND" : "OR");
            if (boost != 1.0f) {
                mm.put("boost", boost);
            }
            return parseMultiMatch(mm, index);
        }

        private int indexOfColonOutsideQuotes(String s) {
            boolean inQuote = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\\') {
                    i++;
                    continue;
                }
                if (c == '"') {
                    inQuote = !inQuote;
                } else if (c == ':' && !inQuote) {
                    return i;
                }
            }
            return -1;
        }

        private String unescape(String s) {
            return s.replace("\\\"", "\"").replace("\\\\", "\\");
        }
    }
}
