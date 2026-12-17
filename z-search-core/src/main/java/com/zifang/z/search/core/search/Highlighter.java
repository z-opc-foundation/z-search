package com.zifang.z.search.core.search;

import com.zifang.z.search.core.analysis.AnalyzerRegistry;
import com.zifang.z.search.core.analysis.Token;
import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.FieldMapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 高亮：基于分析后的词元偏移在原文上包裹命中片段（支持 fragment 截断）。 */
public final class Highlighter {
    private Highlighter() {
    }

    public static Map<String, List<String>> highlight(IndexData index, String docId,
                                                      Map<String, Set<String>> matchedTerms,
                                                      Map<String, Object> config) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (config == null || config.isEmpty() || matchedTerms == null || matchedTerms.isEmpty()) {
            return out;
        }
        List<String> globalPre = stringList(config.get("pre_tags"), List.of("<em>"));
        List<String> globalPost = stringList(config.get("post_tags"), List.of("</em>"));
        Map<String, Object> fieldsCfg = config.get("fields") instanceof Map
                ? castMap(config.get("fields")) : new LinkedHashMap<>();
        Set<String> fieldsToHighlight = new LinkedHashSet<>();
        for (String f : fieldsCfg.keySet()) {
            if (f.contains("*")) {
                String regex = f.replace(".", "\\.").replace("*", ".*");
                for (String mapped : index.getMapping().getFields().keySet()) {
                    if (mapped.matches(regex)) {
                        fieldsToHighlight.add(mapped);
                    }
                }
            } else {
                fieldsToHighlight.add(f);
            }
        }
        if (fieldsToHighlight.isEmpty()) {
            fieldsToHighlight.addAll(matchedTerms.keySet());
        }
        Set<String> allMatched = new LinkedHashSet<>();
        for (Set<String> s : matchedTerms.values()) {
            allMatched.addAll(s);
        }
        Object src = index.getDocs().get(docId);
        for (String field : fieldsToHighlight) {
            Map<String, Object> fcfg = fieldsCfg.get(field) instanceof Map
                    ? castMap(fieldsCfg.get(field)) : Collections.emptyMap();
            boolean requireMatch = !"false".equalsIgnoreCase(String.valueOf(fcfg.getOrDefault("require_field_match", true)));
            Set<String> terms = matchedTerms.get(field);
            if (!requireMatch || terms == null) {
                terms = UnionMerge.of(terms, allMatched);
            }
            if (terms.isEmpty()) {
                continue;
            }
            List<String> pre = stringList(fcfg.get("pre_tags"), globalPre);
            List<String> post = stringList(fcfg.get("post_tags"), globalPost);
            int fragmentSize = intVal(fcfg.get("fragment_size"), 100);
            int numFragments = intVal(fcfg.get("number_of_fragments"), 5);
            FieldMapping fm = index.getMapping().get(field);
            List<String> rawValues = extractStrings(src, field);
            List<String> fragments = new ArrayList<>();
            for (String text : rawValues) {
                if (text == null || text.isEmpty()) {
                    continue;
                }
                List<int[]> spans;
                if (fm != null && isExactType(fm)) {
                    spans = exactSpans(text, terms, fm);
                } else {
                    spans = analyzedSpans(index, fm, text, terms);
                }
                if (spans.isEmpty()) {
                    continue;
                }
                List<int[]> merged = mergeSpans(spans);
                if (numFragments == 0) {
                    String whole = render(text, 0, text.length(), merged, pre, post, false, false);
                    fragments.add(whole);
                    continue;
                }
                fragments.addAll(buildFragments(text, merged, fragmentSize, numFragments, pre, post));
                if (fragments.size() >= numFragments) {
                    break;
                }
            }
            if (!fragments.isEmpty()) {
                out.put(field, fragments.size() > numFragments && numFragments > 0
                        ? fragments.subList(0, numFragments) : fragments);
            }
        }
        return out;
    }

    private static final class UnionMerge {
        static Set<String> of(Set<String> a, Set<String> b) {
            Set<String> out = new LinkedHashSet<>();
            if (a != null) {
                out.addAll(a);
            }
            out.addAll(b);
            return out;
        }
    }

    private static boolean isExactType(FieldMapping fm) {
        return fm.getType() != com.zifang.z.search.core.mapping.FieldType.TEXT;
    }

    private static List<int[]> exactSpans(String text, Set<String> terms, FieldMapping fm) {
        List<int[]> spans = new ArrayList<>();
        if (terms.contains(text)) {
            spans.add(new int[]{0, text.length()});
        }
        return spans;
    }

    private static List<int[]> analyzedSpans(IndexData index, FieldMapping fm, String text, Set<String> terms) {
        String analyzer = fm == null ? "standard" : fm.effectiveAnalyzer();
        List<Token> tokens = AnalyzerRegistry.analyze(analyzer, text, index.getSynonyms());
        List<int[]> spans = new ArrayList<>();
        for (Token t : tokens) {
            if (terms.contains(t.getTerm()) && t.getEndOffset() > t.getStartOffset()) {
                spans.add(new int[]{t.getStartOffset(), t.getEndOffset()});
            }
        }
        return spans;
    }

    private static List<int[]> mergeSpans(List<int[]> spans) {
        spans.sort((a, b) -> Integer.compare(a[0], b[0]));
        List<int[]> merged = new ArrayList<>();
        for (int[] s : spans) {
            if (merged.isEmpty()) {
                merged.add(new int[]{s[0], s[1]});
                continue;
            }
            int[] last = merged.get(merged.size() - 1);
            if (s[0] <= last[1]) {
                last[1] = Math.max(last[1], s[1]);
            } else {
                merged.add(new int[]{s[0], s[1]});
            }
        }
        return merged;
    }

    private static List<String> buildFragments(String text, List<int[]> spans, int fragmentSize,
                                               int maxFragments, List<String> pre, List<String> post) {
        List<String> out = new ArrayList<>();
        int length = text.length();
        if (fragmentSize <= 0 || length <= fragmentSize) {
            out.add(render(text, 0, length, spans, pre, post, false, false));
            return out;
        }
        int idx = 0;
        while (idx < spans.size() && out.size() < maxFragments) {
            int[] first = spans.get(idx);
            int start = first[0];
            int end = first[1];
            idx++;
            // 向前扩展窗口容纳后续命中
            while (idx < spans.size()) {
                int[] s = spans.get(idx);
                if (s[1] - start <= fragmentSize) {
                    end = Math.max(end, s[1]);
                    idx++;
                } else {
                    break;
                }
            }
            int windowStart;
            int windowEnd;
            if (end - start >= fragmentSize) {
                windowStart = start;
                windowEnd = Math.min(length, start + fragmentSize);
            } else {
                int pad = fragmentSize - (end - start);
                windowStart = Math.max(0, start - pad / 2);
                windowEnd = Math.min(length, windowStart + fragmentSize);
                windowStart = Math.max(0, windowEnd - fragmentSize);
            }
            List<int[]> inside = new ArrayList<>();
            for (int[] s : spans) {
                if (s[1] > windowStart && s[0] < windowEnd) {
                    inside.add(new int[]{Math.max(s[0], windowStart), Math.min(s[1], windowEnd)});
                }
            }
            boolean prefixEllipsis = windowStart > 0;
            boolean suffixEllipsis = windowEnd < length;
            String frag = render(text, windowStart, windowEnd, inside, pre, post, prefixEllipsis, suffixEllipsis);
            if (!out.contains(frag)) {
                out.add(frag);
            }
            // 跳过已包含在窗口内的 spans
            while (idx < spans.size() && spans.get(idx)[0] < windowEnd) {
                idx++;
            }
        }
        return out;
    }

    private static String render(String text, int start, int end, List<int[]> spans,
                                 List<String> pre, List<String> post,
                                 boolean prefixEllipsis, boolean suffixEllipsis) {
        StringBuilder sb = new StringBuilder();
        if (prefixEllipsis) {
            sb.append("...");
        }
        int cursor = start;
        for (int[] s : spans) {
            int a = Math.max(s[0], start);
            int b = Math.min(s[1], end);
            if (b <= cursor) {
                continue;
            }
            if (a > cursor) {
                sb.append(text, cursor, a);
            }
            sb.append(pre.get(0)).append(text, a, b).append(post.get(0));
            cursor = b;
        }
        if (cursor < end) {
            sb.append(text, cursor, end);
        }
        if (suffixEllipsis) {
            sb.append("...");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> extractStrings(Object src, String field) {
        List<String> out = new ArrayList<>();
        Object cur = src;
        for (String part : field.split("\\.")) {
            if (cur instanceof Map) {
                cur = ((Map<String, Object>) cur).get(part);
            } else if (cur instanceof List) {
                List<Object> next = new ArrayList<>();
                for (Object item : (List<?>) cur) {
                    if (item instanceof Map) {
                        Object v = ((Map<String, Object>) item).get(part);
                        if (v != null) {
                            next.add(v);
                        }
                    }
                }
                cur = next;
            } else {
                cur = null;
                break;
            }
        }
        collectStrings(cur, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectStrings(Object v, List<String> out) {
        if (v == null) {
            return;
        }
        if (v instanceof Map) {
            for (Object o : ((Map<String, Object>) v).values()) {
                collectStrings(o, out);
            }
        } else if (v instanceof List) {
            for (Object o : (List<?>) v) {
                collectStrings(o, out);
            }
        } else {
            out.add(String.valueOf(v));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static List<String> stringList(Object raw, List<String> def) {
        if (raw instanceof List) {
            List<String> out = new ArrayList<>();
            for (Object o : (List<?>) raw) {
                out.add(String.valueOf(o));
            }
            return out.isEmpty() ? def : out;
        }
        if (raw != null) {
            return List.of(String.valueOf(raw));
        }
        return def;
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
}
