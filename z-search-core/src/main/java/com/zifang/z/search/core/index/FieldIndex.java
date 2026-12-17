package com.zifang.z.search.core.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 单个字段的倒排表 + docValues + 长度统计（用于 BM25）。 */
public final class FieldIndex {
    /** term -> docId -> 词位列表（列表长度即词频）。 */
    private final TreeMap<String, Map<Integer, List<Integer>>> postings = new TreeMap<>();
    private final Map<Integer, Integer> docLengths = new HashMap<>();
    private long totalLength;
    private final Map<Integer, Object> docValues = new HashMap<>();

    public TreeMap<String, Map<Integer, List<Integer>>> getPostings() {
        return postings;
    }

    public Map<Integer, Integer> getDocLengths() {
        return docLengths;
    }

    public long getTotalLength() {
        return totalLength;
    }

    public Map<Integer, Object> getDocValues() {
        return docValues;
    }

    public void addToken(int docId, String term, int position) {
        Map<Integer, List<Integer>> byDoc = postings.computeIfAbsent(term, k -> new LinkedHashMap<>());
        List<Integer> positions = byDoc.computeIfAbsent(docId, k -> new ArrayList<>());
        positions.add(position);
    }

    public void addLength(int docId, int length) {
        if (length <= 0) {
            return;
        }
        Integer prev = docLengths.get(docId);
        int delta = prev == null ? length : length - prev;
        docLengths.put(docId, length);
        totalLength += delta;
    }

    public void addDocValue(int docId, Object value) {
        if (value == null) {
            return;
        }
        Object existing = docValues.get(docId);
        if (existing == null) {
            docValues.put(docId, value);
        } else if (existing instanceof ValueList) {
            ((ValueList) existing).add(value);
        } else {
            ValueList list = new ValueList();
            list.add(existing);
            list.add(value);
            docValues.put(docId, list);
        }
    }

    public void removeDoc(int docId, java.util.Set<String> terms) {
        if (terms != null) {
            for (String term : terms) {
                Map<Integer, List<Integer>> byDoc = postings.get(term);
                if (byDoc != null) {
                    byDoc.remove(docId);
                    if (byDoc.isEmpty()) {
                        postings.remove(term);
                    }
                }
            }
        }
        Integer len = docLengths.remove(docId);
        if (len != null) {
            totalLength -= len;
        }
        docValues.remove(docId);
    }

    public List<Object> valueList(int docId) {
        Object v = docValues.get(docId);
        if (v == null) {
            return null;
        }
        if (v instanceof ValueList) {
            return ((ValueList) v).values;
        }
        List<Object> single = new ArrayList<>(1);
        single.add(v);
        return single;
    }

    public Object singleValue(int docId) {
        Object v = docValues.get(docId);
        if (v instanceof ValueList) {
            List<Object> vals = ((ValueList) v).values;
            return vals.isEmpty() ? null : vals.get(0);
        }
        return v;
    }

    public boolean hasDoc(int docId) {
        return docValues.containsKey(docId);
    }

    /** 标记类型，区分单值与多值列表（外部按 List 处理）。 */
    public static final class ValueList {
        private final List<Object> values = new ArrayList<>(2);

        public void add(Object v) {
            values.add(v);
        }

        public List<Object> getValues() {
            return values;
        }
    }
}
