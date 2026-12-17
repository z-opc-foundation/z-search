package com.zifang.z.search.core.index;

import com.zifang.z.search.core.analysis.AnalyzerRegistry;
import com.zifang.z.search.core.analysis.Token;
import com.zifang.z.search.core.mapping.DateTimes;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.mapping.FieldType;
import com.zifang.z.search.core.mapping.IndexMapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 单索引内存结构：文档源 + 各字段倒排索引 + 映射 + 设置。非线程安全，由 SearchEngine 加锁。 */
public final class IndexData {
    private final String name;
    private final IndexMapping mapping;
    private final Map<String, Object> settings;
    private final Map<String, Map<String, Object>> docs = new LinkedHashMap<>();
    private final Map<String, Integer> idToInt = new HashMap<>();
    private final Map<Integer, String> intToId = new HashMap<>();
    private final Map<String, Long> versions = new HashMap<>();
    private final Map<String, FieldIndex> fieldIndexes = new LinkedHashMap<>();
    private final Map<Integer, Map<String, Set<String>>> docTerms = new HashMap<>();
    private int nextDocId = 0;
    private Map<String, List<String>> synonymCache;
    private int positionIncrementGap = 100;

    public IndexData(String name, IndexMapping mapping, Map<String, Object> settings) {
        this.name = name;
        this.mapping = mapping == null ? new IndexMapping() : mapping;
        this.settings = settings == null ? new LinkedHashMap<>() : new LinkedHashMap<>(settings);
        this.synonymCache = loadSynonyms(this.settings);
        if (this.settings.get("position_increment_gap") instanceof Number) {
            this.positionIncrementGap = ((Number) this.settings.get("position_increment_gap")).intValue();
        }
    }

    public String getName() {
        return name;
    }

    public IndexMapping getMapping() {
        return mapping;
    }

    public Map<String, Object> getSettings() {
        return settings;
    }

    public Map<String, Map<String, Object>> getDocs() {
        return docs;
    }

    public Map<String, Integer> getIdToInt() {
        return idToInt;
    }

    public Map<Integer, String> getIntToId() {
        return intToId;
    }

    public Map<String, Long> getVersions() {
        return versions;
    }

    public Map<String, FieldIndex> getFieldIndexes() {
        return fieldIndexes;
    }

    public Map<Integer, Map<String, Set<String>>> getDocTerms() {
        return docTerms;
    }

    public int getNextDocId() {
        return nextDocId;
    }

    public void setNextDocId(int nextDocId) {
        this.nextDocId = nextDocId;
    }

    public FieldIndex fieldIndex(String field) {
        return fieldIndexes.computeIfAbsent(field, k -> new FieldIndex());
    }

    public FieldIndex existingFieldIndex(String field) {
        return fieldIndexes.get(field);
    }

    public Map<String, List<String>> getSynonyms() {
        return synonymCache;
    }

    public void setSettings(Map<String, Object> newSettings) {
        settings.clear();
        if (newSettings != null) {
            settings.putAll(newSettings);
        }
        synonymCache = loadSynonyms(settings);
    }

    public int maxResultWindow() {
        Object v = settings.get("max_result_window");
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return v == null ? 10000 : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 10000;
        }
    }

    /** 索引单文档；已存在同 id 时先删旧再建，版本号递增。 */
    public long indexDocument(String id, Map<String, Object> source) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("文档 _id 不能为空");
        }
        if (source == null) {
            source = new LinkedHashMap<>();
        }
        long version = versions.getOrDefault(id, 0L) + 1L;
        deleteDocument(id);
        versions.put(id, version);

        Map<String, List<Object>> flattened = new LinkedHashMap<>();
        flatten("", source, flattened);

        // 先完成动态映射（按出现顺序），避免字段映射在索引中途变化
        Map<String, List<Object>> copyAdds = new LinkedHashMap<>();
        for (Map.Entry<String, List<Object>> e : flattened.entrySet()) {
            String path = e.getKey();
            FieldMapping fm = mapping.get(path);
            if (fm == null) {
                Object sample = firstNonNull(e.getValue());
                fm = mapping.getOrCreateDynamic(path, sample);
            }
            if (fm != null) {
                applyCopyTo(path, fm, e.getValue(), copyAdds);
            }
        }
        for (Map.Entry<String, List<Object>> e : copyAdds.entrySet()) {
            flattened.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
            if (mapping.get(e.getKey()) == null) {
                mapping.getOrCreateDynamic(e.getKey(), firstNonNull(e.getValue()));
            }
        }

        int docId = nextDocId++;
        idToInt.put(id, docId);
        intToId.put(docId, id);
        docs.put(id, source);
        Map<String, Set<String>> termsByField = new HashMap<>();

        for (Map.Entry<String, List<Object>> e : flattened.entrySet()) {
            String path = e.getKey();
            FieldMapping fm = mapping.get(path);
            if (fm == null) {
                continue;
            }
            indexField(docId, path, fm, e.getValue(), termsByField);
            // multi-fields 用同一批原始值
            for (Map.Entry<String, FieldMapping> sub : fm.getSubFields().entrySet()) {
                String subPath = path + "." + sub.getKey();
                FieldMapping subFm = mapping.get(subPath) == null ? sub.getValue() : mapping.get(subPath);
                indexField(docId, subPath, subFm, e.getValue(), termsByField);
            }
        }
        docTerms.put(docId, termsByField);
        return version;
    }

    public boolean deleteDocument(String id) {
        if (id == null) {
            return false;
        }
        Integer docId = idToInt.remove(id);
        if (docId == null) {
            return false;
        }
        intToId.remove(docId);
        docs.remove(id);
        Map<String, Set<String>> termsByField = docTerms.remove(docId);
        if (termsByField != null) {
            for (Map.Entry<String, Set<String>> e : termsByField.entrySet()) {
                FieldIndex fi = fieldIndexes.get(e.getKey());
                if (fi != null) {
                    fi.removeDoc(docId, e.getValue());
                }
            }
        }
        versions.remove(id);
        return true;
    }

    private void indexField(int docId, String path, FieldMapping fm, List<Object> rawValues,
                            Map<String, Set<String>> termsByField) {
        if (fm == null || rawValues == null || rawValues.isEmpty()) {
            return;
        }
        FieldIndex fi = fieldIndex(path);
        Set<String> terms = termsByField.computeIfAbsent(path, k -> new LinkedHashSet<>());
        int positionBase = 0;
        for (Object raw : rawValues) {
            if (raw == null) {
                continue;
            }
            switch (fm.getType()) {
                case TEXT: {
                    String text = String.valueOf(raw);
                    fi.addDocValue(docId, text);
                    if (!fm.isIndexed()) {
                        break;
                    }
                    List<Token> tokens = AnalyzerRegistry.analyze(fm.effectiveAnalyzer(), text, synonymCache);
                    int maxPos = -1;
                    for (Token t : tokens) {
                        fi.addToken(docId, t.getTerm(), positionBase + t.getPosition());
                        terms.add(t.getTerm());
                        maxPos = Math.max(maxPos, t.getPosition());
                    }
                    if (!tokens.isEmpty()) {
                        fi.addLength(docId, tokens.size());
                    }
                    positionBase += maxPos + 1 + positionIncrementGap;
                    break;
                }
                case KEYWORD:
                case OBJECT: {
                    if (fm.getType() == FieldType.OBJECT) {
                        break;
                    }
                    String s = String.valueOf(raw);
                    fi.addDocValue(docId, s);
                    if (!fm.isIndexed()) {
                        break;
                    }
                    if (fm.getIgnoreAbove() > 0 && s.length() > fm.getIgnoreAbove()) {
                        break;
                    }
                    fi.addToken(docId, s, positionBase);
                    terms.add(s);
                    fi.addLength(docId, 1);
                    positionBase += 1 + positionIncrementGap;
                    break;
                }
                case LONG:
                case INTEGER: {
                    Long lv = toLong(raw, path);
                    if (lv != null) {
                        fi.addDocValue(docId, lv);
                        fi.addToken(docId, Long.toString(lv), positionBase);
                        terms.add(Long.toString(lv));
                        fi.addLength(docId, 1);
                    }
                    positionBase += 1 + positionIncrementGap;
                    break;
                }
                case DOUBLE:
                case FLOAT: {
                    Double dv = toDouble(raw, path);
                    if (dv != null) {
                        fi.addDocValue(docId, dv);
                        fi.addToken(docId, Double.toString(dv), positionBase);
                        terms.add(Double.toString(dv));
                        fi.addLength(docId, 1);
                    }
                    positionBase += 1 + positionIncrementGap;
                    break;
                }
                case BOOLEAN: {
                    Boolean bv = toBoolean(raw);
                    if (bv != null) {
                        fi.addDocValue(docId, bv);
                        fi.addToken(docId, Boolean.toString(bv), positionBase);
                        terms.add(Boolean.toString(bv));
                        fi.addLength(docId, 1);
                    }
                    positionBase += 1 + positionIncrementGap;
                    break;
                }
                case DATE: {
                    Long ms = DateTimes.parse(raw, fm.getFormat());
                    if (ms == null) {
                        throw new IllegalArgumentException("字段 [" + path + "] 日期格式无法解析: " + raw);
                    }
                    fi.addDocValue(docId, ms);
                    fi.addToken(docId, Long.toString(ms), positionBase);
                    terms.add(Long.toString(ms));
                    fi.addLength(docId, 1);
                    positionBase += 1 + positionIncrementGap;
                    break;
                }
                default:
                    break;
            }
        }
    }

    private void applyCopyTo(String path, FieldMapping fm, List<Object> values,
                             Map<String, List<Object>> copyAdds) {
        if (fm.getCopyTo() == null || fm.getCopyTo().isEmpty()) {
            return;
        }
        for (String target : fm.getCopyTo()) {
            if (target == null || target.isEmpty() || target.equals(path)) {
                continue;
            }
            copyAdds.computeIfAbsent(target, k -> new ArrayList<>()).addAll(values);
        }
    }

    @SuppressWarnings("unchecked")
    private void flatten(String prefix, Object value, Map<String, List<Object>> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) value;
            for (Map.Entry<String, Object> e : map.entrySet()) {
                String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
                flatten(key, e.getValue(), out);
            }
        } else if (value instanceof List) {
            for (Object item : (List<Object>) value) {
                flatten(prefix, item, out);
            }
        } else if (!prefix.isEmpty()) {
            out.computeIfAbsent(prefix, k -> new ArrayList<>()).add(value);
        }
    }

    private static Object firstNonNull(List<Object> list) {
        if (list == null) {
            return null;
        }
        for (Object o : list) {
            if (o != null) {
                return o;
            }
        }
        return null;
    }

    private Long toLong(Object raw, String path) {
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("字段 [" + path + "] 不是合法整数: " + raw);
        }
    }

    private Double toDouble(Object raw, String path) {
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("字段 [" + path + "] 不是合法数值: " + raw);
        }
    }

    private Boolean toBoolean(Object raw) {
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        String s = String.valueOf(raw).trim().toLowerCase();
        if ("true".equals(s)) {
            return Boolean.TRUE;
        }
        if ("false".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    public Set<String> docIdsForInts(Set<Integer> docIds) {
        Set<String> out = new LinkedHashSet<>();
        for (Integer d : docIds) {
            String id = intToId.get(d);
            if (id != null) {
                out.add(id);
            }
        }
        return out;
    }

    public Object getFieldValue(String id, String path) {
        Integer docId = idToInt.get(id);
        if (docId == null) {
            return null;
        }
        Map<String, Object> src = docs.get(id);
        if (src == null) {
            return null;
        }
        Object cur = src;
        for (String part : path.split("\\.")) {
            if (cur instanceof Map) {
                cur = ((Map<?, ?>) cur).get(part);
            } else {
                return null;
            }
        }
        return cur;
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> loadSynonyms(Map<String, Object> s) {
        List<String> rules = null;
        Object top = s.get("synonyms");
        if (top instanceof List) {
            rules = new ArrayList<>();
            for (Object o : (List<Object>) top) {
                rules.add(String.valueOf(o));
            }
        } else if (top instanceof String) {
            rules = List.of((String) top);
        } else if (s.get("analysis") instanceof Map) {
            Map<String, Object> analysis = (Map<String, Object>) s.get("analysis");
            if (analysis.get("synonyms") instanceof List) {
                rules = new ArrayList<>();
                for (Object o : (List<Object>) analysis.get("synonyms")) {
                    rules.add(String.valueOf(o));
                }
            } else if (analysis.get("filter") instanceof Map) {
                Map<String, Object> filters = (Map<String, Object>) analysis.get("filter");
                for (Object f : filters.values()) {
                    if (f instanceof Map && ((Map<String, Object>) f).get("synonyms") instanceof List) {
                        if (rules == null) {
                            rules = new ArrayList<>();
                        }
                        for (Object o : (List<Object>) ((Map<String, Object>) f).get("synonyms")) {
                            rules.add(String.valueOf(o));
                        }
                    }
                }
            }
        }
        return rules == null ? Collections.emptyMap() : AnalyzerRegistry.parseSynonyms(rules);
    }
}
