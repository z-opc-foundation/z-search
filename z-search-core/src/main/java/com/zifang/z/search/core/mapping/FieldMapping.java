package com.zifang.z.search.core.mapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class FieldMapping {
    private FieldType type = FieldType.TEXT;
    private String analyzer;
    private String searchAnalyzer;
    private boolean indexed = true;
    private boolean stored = false;
    private boolean docValues = true;
    private String format;
    private int ignoreAbove = 256;
    private Double boost = 1.0;
    private Map<String, FieldMapping> subFields = new LinkedHashMap<>();
    private List<String> copyTo = new ArrayList<>();

    public FieldType getType() {
        return type;
    }

    public void setType(FieldType type) {
        this.type = type;
    }

    public String getAnalyzer() {
        return analyzer;
    }

    public void setAnalyzer(String analyzer) {
        this.analyzer = analyzer;
    }

    public String getSearchAnalyzer() {
        return searchAnalyzer;
    }

    public void setSearchAnalyzer(String searchAnalyzer) {
        this.searchAnalyzer = searchAnalyzer;
    }

    public boolean isIndexed() {
        return indexed;
    }

    public void setIndexed(boolean indexed) {
        this.indexed = indexed;
    }

    public boolean isStored() {
        return stored;
    }

    public void setStored(boolean stored) {
        this.stored = stored;
    }

    public boolean isDocValues() {
        return docValues;
    }

    public void setDocValues(boolean docValues) {
        this.docValues = docValues;
    }

    public String getFormat() {
        return format;
    }

    public void setFormat(String format) {
        this.format = format;
    }

    public int getIgnoreAbove() {
        return ignoreAbove;
    }

    public void setIgnoreAbove(int ignoreAbove) {
        this.ignoreAbove = ignoreAbove;
    }

    public Double getBoost() {
        return boost;
    }

    public void setBoost(Double boost) {
        this.boost = boost == null ? 1.0 : boost;
    }

    public Map<String, FieldMapping> getSubFields() {
        return subFields;
    }

    public List<String> getCopyTo() {
        return copyTo;
    }

    public String effectiveAnalyzer() {
        if (analyzer != null && !analyzer.isEmpty()) {
            return analyzer;
        }
        return type == FieldType.KEYWORD ? "keyword" : "standard";
    }

    public String effectiveSearchAnalyzer() {
        if (searchAnalyzer != null && !searchAnalyzer.isEmpty()) {
            return searchAnalyzer;
        }
        return effectiveAnalyzer();
    }

    @SuppressWarnings("unchecked")
    public static FieldMapping fromMap(Map<String, Object> raw) {
        FieldMapping fm = new FieldMapping();
        if (raw == null) {
            return fm;
        }
        if (raw.containsKey("type")) {
            fm.type = FieldType.parse(String.valueOf(raw.get("type")));
        }
        if (raw.containsKey("analyzer")) {
            fm.analyzer = String.valueOf(raw.get("analyzer"));
        }
        if (raw.containsKey("search_analyzer")) {
            fm.searchAnalyzer = String.valueOf(raw.get("search_analyzer"));
        }
        if (raw.containsKey("index")) {
            fm.indexed = !"false".equalsIgnoreCase(String.valueOf(raw.get("index")));
        }
        if (raw.containsKey("store")) {
            fm.stored = Boolean.parseBoolean(String.valueOf(raw.get("store")));
        }
        if (raw.containsKey("doc_values")) {
            fm.docValues = Boolean.parseBoolean(String.valueOf(raw.get("doc_values")));
        }
        if (raw.containsKey("format")) {
            fm.format = String.valueOf(raw.get("format"));
        }
        if (raw.containsKey("ignore_above")) {
            fm.ignoreAbove = intVal(raw.get("ignore_above"), 256);
        }
        if (raw.containsKey("boost")) {
            fm.boost = doubleVal(raw.get("boost"), 1.0);
        }
        if (raw.containsKey("fields") && raw.get("fields") instanceof Map) {
            Map<String, Object> subs = (Map<String, Object>) raw.get("fields");
            for (Map.Entry<String, Object> e : subs.entrySet()) {
                if (e.getValue() instanceof Map) {
                    fm.subFields.put(e.getKey(), fromMap((Map<String, Object>) e.getValue()));
                }
            }
        }
        if (raw.containsKey("copy_to")) {
            Object ct = raw.get("copy_to");
            if (ct instanceof List) {
                for (Object o : (List<Object>) ct) {
                    if (o != null) {
                        fm.copyTo.add(String.valueOf(o));
                    }
                }
            } else if (ct != null) {
                fm.copyTo.add(String.valueOf(ct));
            }
        }
        return fm;
    }

    public Map<String, Object> toMap(boolean includeSubFields) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type.esName());
        if (analyzer != null) {
            m.put("analyzer", analyzer);
        }
        if (searchAnalyzer != null) {
            m.put("search_analyzer", searchAnalyzer);
        }
        if (!indexed) {
            m.put("index", false);
        }
        if (stored) {
            m.put("store", true);
        }
        if (!docValues) {
            m.put("doc_values", false);
        }
        if (format != null) {
            m.put("format", format);
        }
        if (boost != null && Math.abs(boost - 1.0) > 1e-9) {
            m.put("boost", boost);
        }
        if (!copyTo.isEmpty()) {
            m.put("copy_to", new ArrayList<>(copyTo));
        }
        if (includeSubFields && !subFields.isEmpty()) {
            Map<String, Object> subs = new LinkedHashMap<>();
            for (Map.Entry<String, FieldMapping> e : subFields.entrySet()) {
                subs.put(e.getKey(), e.getValue().toMap(true));
            }
            m.put("fields", subs);
        }
        return Collections.unmodifiableMap(m);
    }

    private static int intVal(Object o, int def) {
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return def;
        }
    }

    private static double doubleVal(Object o, double def) {
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Exception e) {
            return def;
        }
    }
}
