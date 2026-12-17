package com.zifang.z.search.core.query;

import com.zifang.z.search.core.analysis.AnalyzerRegistry;
import com.zifang.z.search.core.analysis.Token;
import com.zifang.z.search.core.index.FieldIndex;
import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.mapping.FieldType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 需要分词/组合的查询：match / match_phrase / multi_match / bool / constant_score。 */
public final class AnalyzedQueries {
    private AnalyzedQueries() {
    }

    static int parseFuzziness(Object raw, String term) {
        if (raw == null) {
            return 0;
        }
        String s = String.valueOf(raw).trim().toUpperCase();
        if (s.isEmpty() || "0".equals(s)) {
            return 0;
        }
        if ("AUTO".equals(s)) {
            int len = term == null ? 0 : term.length();
            return len <= 2 ? 0 : (len <= 5 ? 1 : 2);
        }
        try {
            return Math.max(0, Math.min(2, Integer.parseInt(s)));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static int minShouldMatch(Object raw, int clauses, boolean hasMustOrFilter) {
        if (raw == null) {
            return hasMustOrFilter ? 0 : (clauses > 0 ? 1 : 0);
        }
        if (raw instanceof Number) {
            int n = ((Number) raw).intValue();
            return n < 0 ? Math.max(0, clauses + n) : Math.min(clauses, n);
        }
        String s = String.valueOf(raw).trim();
        if (s.endsWith("%")) {
            try {
                double pct = Double.parseDouble(s.substring(0, s.length() - 1));
                int required = (int) Math.ceil(clauses * pct / 100.0);
                return Math.max(0, Math.min(clauses, required));
            } catch (NumberFormatException e) {
                return hasMustOrFilter ? 0 : 1;
            }
        }
        try {
            int n = Integer.parseInt(s);
            return n < 0 ? Math.max(0, clauses + n) : Math.min(clauses, n);
        } catch (NumberFormatException e) {
            return hasMustOrFilter ? 0 : (clauses > 0 ? 1 : 0);
        }
    }

    static Map<Integer, Set<String>> groupByPosition(List<Token> tokens) {
        Map<Integer, Set<String>> groups = new LinkedHashMap<>();
        for (Token t : tokens) {
            groups.computeIfAbsent(t.getPosition(), k -> new LinkedHashSet<>()).add(t.getTerm());
        }
        return groups;
    }

    public static final class MatchNode implements QueryNode {
        final String field;
        final String text;
        final String operator;
        final String analyzer;
        final Object minimumShouldMatch;
        final String fuzziness;
        final float boost;

        public MatchNode(String field, String text, String operator, String analyzer,
                         Object minimumShouldMatch, String fuzziness, float boost) {
            this.field = field;
            this.text = text;
            this.operator = operator == null ? "OR" : operator.toUpperCase();
            this.analyzer = analyzer;
            this.minimumShouldMatch = minimumShouldMatch;
            this.fuzziness = fuzziness;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            return evaluate(ctx, null);
        }

        Map<Integer, Float> evaluate(EvalContext ctx, Map<Integer, Float> onlyDocs) {
            Map<Integer, Float> out = new HashMap<>();
            FieldMapping fm = ctx.index().getMapping().get(field);
            if (fm == null || text == null) {
                return out;
            }
            if (fm.getType() != FieldType.TEXT) {
                return new QueryNodes.TermNode(field, text, boost).evaluate(ctx);
            }
            List<Token> tokens = AnalyzerRegistry.analyze(analyzer != null ? analyzer : fm.effectiveSearchAnalyzer(),
                    text, ctx.index().getSynonyms());
            if (tokens.isEmpty()) {
                return out;
            }
            Map<Integer, Set<String>> groups = groupByPosition(tokens);
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi == null) {
                return out;
            }
            Map<Integer, Integer> matchedGroups = new HashMap<>();
            Map<Integer, Float> scores = new HashMap<>();
            for (Set<String> group : groups.values()) {
                Map<Integer, Float> best = new HashMap<>();
                for (String baseTerm : group) {
                    int edits = parseFuzziness(fuzziness, baseTerm);
                    Map<String, Float> variants = new LinkedHashMap<>();
                    variants.put(baseTerm, 1.0f);
                    if (edits > 0) {
                        for (String cand : QueryNodes.fuzzyExpand(fi, baseTerm, edits)) {
                            if (!variants.containsKey(cand)) {
                                int dist = QueryNodes.levenshtein(baseTerm, cand);
                                variants.put(cand, 1.0f / (1 + dist));
                            }
                        }
                    }
                    for (Map.Entry<String, Float> v : variants.entrySet()) {
                        Map<Integer, List<Integer>> byDoc = fi.getPostings().get(v.getKey());
                        if (byDoc == null) {
                            continue;
                        }
                        for (Integer d : byDoc.keySet()) {
                            if (onlyDocs != null && !onlyDocs.containsKey(d)) {
                                continue;
                            }
                            float s = ctx.bm25(field, v.getKey(), d) * v.getValue();
                            Float prev = best.get(d);
                            if (prev == null || s > prev) {
                                best.put(d, s);
                            }
                        }
                    }
                }
                for (Map.Entry<Integer, Float> e : best.entrySet()) {
                    matchedGroups.merge(e.getKey(), 1, Integer::sum);
                    scores.merge(e.getKey(), e.getValue(), Float::sum);
                }
            }
            int required;
            if ("AND".equals(operator)) {
                required = Math.max(groups.size(), minimumShouldMatch == null ? 0
                        : minShouldMatch(minimumShouldMatch, groups.size(), false));
            } else {
                required = minShouldMatch(minimumShouldMatch, groups.size(), false);
                if (required <= 0) {
                    required = 1;
                }
            }
            for (Map.Entry<Integer, Integer> e : matchedGroups.entrySet()) {
                if (e.getValue() >= required) {
                    out.put(e.getKey(), scores.get(e.getKey()) * boost);
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            FieldMapping fm = index.getMapping().get(field);
            if (fm == null || text == null) {
                return;
            }
            Set<String> set = fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>());
            if (fm.getType() != FieldType.TEXT) {
                set.add(text);
                return;
            }
            FieldIndex fi = index.existingFieldIndex(field);
            List<Token> tokens = AnalyzerRegistry.analyze(analyzer != null ? analyzer : fm.effectiveSearchAnalyzer(),
                    text, index.getSynonyms());
            for (Token t : tokens) {
                set.add(t.getTerm());
                int edits = parseFuzziness(fuzziness, t.getTerm());
                if (edits > 0) {
                    set.addAll(QueryNodes.fuzzyExpand(fi, t.getTerm(), edits));
                }
            }
        }
    }

    public static final class PhraseNode implements QueryNode {
        final String field;
        final String text;
        final int slop;
        final String analyzer;
        final float boost;

        public PhraseNode(String field, String text, int slop, String analyzer, float boost) {
            this.field = field;
            this.text = text;
            this.slop = Math.max(0, slop);
            this.analyzer = analyzer;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            FieldMapping fm = ctx.index().getMapping().get(field);
            if (fm == null || text == null) {
                return out;
            }
            if (fm.getType() != FieldType.TEXT) {
                return new QueryNodes.TermNode(field, text, boost).evaluate(ctx);
            }
            List<Token> tokens = AnalyzerRegistry.analyze(analyzer != null ? analyzer : fm.effectiveSearchAnalyzer(),
                    text, ctx.index().getSynonyms());
            if (tokens.isEmpty()) {
                return out;
            }
            Map<Integer, Set<String>> groups = groupByPosition(tokens);
            FieldIndex fi = ctx.index().existingFieldIndex(field);
            if (fi == null) {
                return out;
            }
            List<List<String>> groupTerms = new ArrayList<>();
            for (Set<String> g : groups.values()) {
                groupTerms.add(new ArrayList<>(g));
            }
            // 每个查询位置组 -> 文档 -> 排序后的词位列表
            List<Map<Integer, List<Integer>>> groupPositions = new ArrayList<>();
            for (List<String> terms : groupTerms) {
                Map<Integer, Set<Integer>> merged = new HashMap<>();
                for (String term : terms) {
                    Map<Integer, List<Integer>> byDoc = fi.getPostings().get(term);
                    if (byDoc == null) {
                        continue;
                    }
                    for (Map.Entry<Integer, List<Integer>> e : byDoc.entrySet()) {
                        merged.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
                    }
                }
                Map<Integer, List<Integer>> sorted = new HashMap<>();
                for (Map.Entry<Integer, Set<Integer>> e : merged.entrySet()) {
                    List<Integer> list = new ArrayList<>(e.getValue());
                    list.sort(Integer::compareTo);
                    sorted.put(e.getKey(), list);
                }
                groupPositions.add(sorted);
            }
            Set<Integer> candidates = new LinkedHashSet<>(groupPositions.get(0).keySet());
            for (int i = 1; i < groupPositions.size(); i++) {
                candidates.retainAll(groupPositions.get(i).keySet());
                if (candidates.isEmpty()) {
                    return out;
                }
            }
            for (Integer docId : candidates) {
                if (matchesPhrase(groupPositions, docId, 0, -1, slop)) {
                    float score = 0f;
                    for (List<String> terms : groupTerms) {
                        float best = 0f;
                        for (String term : terms) {
                            float s = ctx.bm25(field, term, docId);
                            if (s > best) {
                                best = s;
                            }
                        }
                        score += best;
                    }
                    out.put(docId, score * boost);
                }
            }
            return out;
        }

        private boolean matchesPhrase(List<Map<Integer, List<Integer>>> groupPositions,
                                      int docId, int groupIdx, int lastPos, int remainingSlop) {
            if (groupIdx >= groupPositions.size()) {
                return true;
            }
            List<Integer> positions = groupPositions.get(groupIdx).get(docId);
            if (positions == null) {
                return false;
            }
            for (Integer pos : positions) {
                if (pos <= lastPos) {
                    continue;
                }
                if (lastPos < 0) {
                    if (matchesPhrase(groupPositions, docId, groupIdx + 1, pos, remainingSlop)) {
                        return true;
                    }
                    continue;
                }
                int gap = pos - lastPos - 1;
                if (gap > remainingSlop) {
                    continue;
                }
                if (matchesPhrase(groupPositions, docId, groupIdx + 1, pos, remainingSlop - gap)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            FieldMapping fm = index.getMapping().get(field);
            if (fm == null || text == null) {
                return;
            }
            Set<String> set = fieldTerms.computeIfAbsent(field, k -> new LinkedHashSet<>());
            List<Token> tokens = AnalyzerRegistry.analyze(analyzer != null ? analyzer : fm.effectiveSearchAnalyzer(),
                    text, index.getSynonyms());
            for (Token t : tokens) {
                set.add(t.getTerm());
            }
        }
    }

    public static final class MultiMatchNode implements QueryNode {
        private final List<QueryNode> subQueries;
        private final boolean sumScores;

        public MultiMatchNode(List<QueryNode> subQueries, boolean sumScores) {
            this.subQueries = subQueries;
            this.sumScores = sumScores;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            for (QueryNode q : subQueries) {
                Map<Integer, Float> part = q.evaluate(ctx);
                for (Map.Entry<Integer, Float> e : part.entrySet()) {
                    if (sumScores) {
                        out.merge(e.getKey(), e.getValue(), Float::sum);
                    } else {
                        Float prev = out.get(e.getKey());
                        if (prev == null || e.getValue() > prev) {
                            out.put(e.getKey(), e.getValue());
                        }
                    }
                }
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            for (QueryNode q : subQueries) {
                q.collectTerms(fieldTerms, index);
            }
        }
    }

    public static final class ConstantScoreNode implements QueryNode {
        private final QueryNode filter;
        private final float boost;

        public ConstantScoreNode(QueryNode filter, float boost) {
            this.filter = filter;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            Map<Integer, Float> out = new HashMap<>();
            for (Integer d : filter.evaluate(ctx).keySet()) {
                out.put(d, boost);
            }
            return out;
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            filter.collectTerms(fieldTerms, index);
        }
    }

    public static final class BoolNode implements QueryNode {
        private final List<QueryNode> must;
        private final List<QueryNode> filter;
        private final List<QueryNode> should;
        private final List<QueryNode> mustNot;
        private final Object minimumShouldMatch;
        private final float boost;

        public BoolNode(List<QueryNode> must, List<QueryNode> filter, List<QueryNode> should,
                        List<QueryNode> mustNot, Object minimumShouldMatch, float boost) {
            this.must = must == null ? List.of() : must;
            this.filter = filter == null ? List.of() : filter;
            this.should = should == null ? List.of() : should;
            this.mustNot = mustNot == null ? List.of() : mustNot;
            this.minimumShouldMatch = minimumShouldMatch;
            this.boost = boost;
        }

        @Override
        public Map<Integer, Float> evaluate(EvalContext ctx) {
            if (must.isEmpty() && filter.isEmpty() && should.isEmpty()) {
                Map<Integer, Float> base = new HashMap<>();
                for (Integer d : ctx.allDocIds()) {
                    base.put(d, 0f);
                }
                subtract(ctx, base);
                return base;
            }
            Map<Integer, Float> result = null;
            for (QueryNode q : must) {
                Map<Integer, Float> m = q.evaluate(ctx);
                if (result == null) {
                    result = new HashMap<>(m);
                } else {
                    result = QueryNodes.intersectMaps(List.of(result, m), true);
                }
            }
            for (QueryNode q : filter) {
                Map<Integer, Float> m = q.evaluate(ctx);
                if (result == null) {
                    result = zeroScores(m);
                } else {
                    result.keySet().retainAll(m.keySet());
                }
            }
            if (result == null) {
                result = new HashMap<>();
            }
            if (!should.isEmpty()) {
                List<Map<Integer, Float>> shouldMaps = new ArrayList<>();
                for (QueryNode q : should) {
                    shouldMaps.add(q.evaluate(ctx));
                }
                boolean hasMustOrFilter = !must.isEmpty() || !filter.isEmpty();
                int required = minShouldMatch(minimumShouldMatch, should.size(), hasMustOrFilter);
                if (required <= 0 && !hasMustOrFilter) {
                    required = 1;
                }
                if (!hasMustOrFilter) {
                    Map<Integer, Integer> counts = new HashMap<>();
                    Map<Integer, Float> sums = new HashMap<>();
                    for (Map<Integer, Float> m : shouldMaps) {
                        for (Map.Entry<Integer, Float> e : m.entrySet()) {
                            counts.merge(e.getKey(), 1, Integer::sum);
                            sums.merge(e.getKey(), e.getValue(), Float::sum);
                        }
                    }
                    for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
                        if (e.getValue() >= required) {
                            result.put(e.getKey(), sums.get(e.getKey()));
                        }
                    }
                } else {
                    Map<Integer, Float> additions = new HashMap<>();
                    Map<Integer, Integer> counts = new HashMap<>();
                    for (Map<Integer, Float> m : shouldMaps) {
                        for (Map.Entry<Integer, Float> e : m.entrySet()) {
                            if (!result.containsKey(e.getKey())) {
                                continue;
                            }
                            counts.merge(e.getKey(), 1, Integer::sum);
                            additions.merge(e.getKey(), e.getValue(), Float::sum);
                        }
                    }
                    if (required > 0) {
                        for (Integer d : new ArrayList<>(result.keySet())) {
                            if (counts.getOrDefault(d, 0) < required) {
                                result.remove(d);
                            }
                        }
                    }
                    for (Integer d : result.keySet()) {
                        result.put(d, result.get(d) + additions.getOrDefault(d, 0f));
                    }
                }
            }
            subtract(ctx, result);
            if (boost != 1.0f) {
                for (Map.Entry<Integer, Float> e : result.entrySet()) {
                    e.setValue(e.getValue() * boost);
                }
            }
            return result;
        }

        private Map<Integer, Float> zeroScores(Map<Integer, Float> docs) {
            Map<Integer, Float> out = new HashMap<>();
            for (Integer d : docs.keySet()) {
                out.put(d, 0f);
            }
            return out;
        }

        private void subtract(EvalContext ctx, Map<Integer, Float> result) {
            if (mustNot.isEmpty()) {
                return;
            }
            Set<Integer> excluded = new HashSet<>();
            for (QueryNode q : mustNot) {
                excluded.addAll(q.evaluate(ctx).keySet());
            }
            result.keySet().removeAll(excluded);
        }

        @Override
        public void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
            for (List<QueryNode> list : List.of(must, filter, should)) {
                for (QueryNode q : list) {
                    q.collectTerms(fieldTerms, index);
                }
            }
        }
    }
}
