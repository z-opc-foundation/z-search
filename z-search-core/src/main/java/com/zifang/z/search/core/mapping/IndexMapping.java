package com.zifang.z.search.core.mapping;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 索引映射：字段路径 -> FieldMapping（对象字段扁平化为点路径，multi-fields 亦展开注册）。 */
public final class IndexMapping {

    public enum Dynamic {
        TRUE, FALSE, STRICT;

        public static Dynamic parse(Object raw) {
            if (raw == null) {
                return TRUE;
            }
            String s = String.valueOf(raw).trim().toUpperCase();
            if ("FALSE".equals(s)) {
                return FALSE;
            }
            if ("STRICT".equals(s)) {
                return STRICT;
            }
            return s.equals("TRUE") ? TRUE : TRUE;
        }
    }

    private final Map<String, FieldMapping> fields = new LinkedHashMap<>();
    private Dynamic dynamic = Dynamic.TRUE;

    public Map<String, FieldMapping> getFields() {
        return fields;
    }

    public Dynamic getDynamic() {
        return dynamic;
    }

    public void setDynamic(Dynamic dynamic) {
        this.dynamic = dynamic;
    }

    public FieldMapping get(String path) {
        return fields.get(path);
    }

    public boolean hasField(String path) {
        return fields.containsKey(path);
    }

    @SuppressWarnings("unchecked")
    public static IndexMapping fromMap(Map<String, Object> raw) {
        IndexMapping im = new IndexMapping();
        if (raw == null) {
            return im;
        }
        Map<String, Object> root = raw;
        if (raw.get("mappings") instanceof Map) {
            root = (Map<String, Object>) raw.get("mappings");
        }
        if (root.containsKey("dynamic")) {
            im.dynamic = Dynamic.parse(root.get("dynamic"));
        }
        Map<String, Object> props = null;
        if (root.get("properties") instanceof Map) {
            props = (Map<String, Object>) root.get("properties");
        } else {
            boolean looksLikeProps = !root.isEmpty();
            for (Map.Entry<String, Object> e : root.entrySet()) {
                if (!(e.getValue() instanceof Map)) {
                    looksLikeProps = false;
                    break;
                }
            }
            if (looksLikeProps && !root.containsKey("dynamic")) {
                props = root;
            }
        }
        if (props != null) {
            im.putProperties("", props);
        }
        return im;
    }

    @SuppressWarnings("unchecked")
    private void putProperties(String prefix, Map<String, Object> props) {
        for (Map.Entry<String, Object> e : props.entrySet()) {
            if (!(e.getValue() instanceof Map)) {
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) e.getValue();
            String name = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            if (m.get("properties") instanceof Map) {
                putProperties(name, (Map<String, Object>) m.get("properties"));
                // 同时记录对象路径本身，便于 exists 查询
                FieldMapping obj = new FieldMapping();
                obj.setType(FieldType.OBJECT);
                fields.put(name, obj);
                continue;
            }
            FieldMapping fm = FieldMapping.fromMap(m);
            fields.put(name, fm);
            for (Map.Entry<String, FieldMapping> sub : fm.getSubFields().entrySet()) {
                fields.put(name + "." + sub.getKey(), sub.getValue());
            }
        }
    }

    /** 合并新增字段（PUT _mapping）并返回是否有变化。 */
    public boolean merge(IndexMapping other) {
        boolean changed = false;
        for (Map.Entry<String, FieldMapping> e : other.fields.entrySet()) {
            FieldMapping existing = fields.get(e.getKey());
            if (existing == null) {
                fields.put(e.getKey(), e.getValue());
                changed = true;
            } else if (existing.getType() != e.getValue().getType()) {
                throw new IllegalArgumentException("字段 [" + e.getKey() + "] 类型冲突: 已有 "
                        + existing.getType().esName() + "，不能改为 " + e.getValue().getType().esName());
            }
        }
        if (other.dynamic != Dynamic.TRUE || dynamic != Dynamic.TRUE) {
            if (dynamic == Dynamic.TRUE && other.dynamic != Dynamic.TRUE) {
                dynamic = other.dynamic;
                changed = true;
            }
        }
        return changed;
    }

    /**
     * 动态映射：按样本值推断字段并注册。返回 null 表示字段被 dynamic=false/strict 拒绝或为对象。
     */
    public FieldMapping getOrCreateDynamic(String path, Object sample) {
        FieldMapping existing = fields.get(path);
        if (existing != null) {
            return existing;
        }
        if (dynamic == Dynamic.STRICT) {
            throw new IllegalArgumentException("strict 动态映射拒绝未知字段: " + path);
        }
        if (dynamic == Dynamic.FALSE) {
            return null;
        }
        FieldMapping fm = infer(path, sample);
        if (fm == null || fm.getType() == FieldType.OBJECT) {
            return fm;
        }
        fields.put(path, fm);
        for (Map.Entry<String, FieldMapping> sub : fm.getSubFields().entrySet()) {
            fields.put(path + "." + sub.getKey(), sub.getValue());
        }
        return fm;
    }

    private FieldMapping infer(String path, Object sample) {
        if (sample == null) {
            return null;
        }
        if (sample instanceof Map) {
            FieldMapping obj = new FieldMapping();
            obj.setType(FieldType.OBJECT);
            fields.put(path, obj);
            return obj;
        }
        if (sample instanceof List) {
            List<?> list = (List<?>) sample;
            if (list.isEmpty()) {
                return null;
            }
            Object first = null;
            for (Object o : list) {
                if (o != null) {
                    first = o;
                    break;
                }
            }
            return infer(path, first);
        }
        FieldMapping fm = new FieldMapping();
        if (sample instanceof Boolean) {
            fm.setType(FieldType.BOOLEAN);
        } else if (sample instanceof Integer || sample instanceof Short || sample instanceof Byte) {
            fm.setType(FieldType.LONG);
        } else if (sample instanceof Long) {
            fm.setType(FieldType.LONG);
        } else if (sample instanceof Number) {
            fm.setType(FieldType.DOUBLE);
        } else {
            String s = String.valueOf(sample);
            if (DateTimes.looksLikeDate(s)) {
                fm.setType(FieldType.DATE);
                fm.setFormat("strict_date_optional_time||epoch_millis");
            } else {
                fm.setType(FieldType.TEXT);
                fm.setAnalyzer("standard");
                FieldMapping kw = new FieldMapping();
                kw.setType(FieldType.KEYWORD);
                kw.setAnalyzer("keyword");
                fm.getSubFields().put("keyword", kw);
            }
        }
        return fm;
    }

    /** 序列化为 ES 风格 {"dynamic":..., "properties": {field: mapping}}（multi-fields 嵌套还原）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> root = new LinkedHashMap<>();
        if (dynamic != Dynamic.TRUE) {
            root.put("dynamic", dynamic.name().toLowerCase());
        }
        Map<String, Object> props = new LinkedHashMap<>();
        for (Map.Entry<String, FieldMapping> e : fields.entrySet()) {
            FieldMapping fm = e.getValue();
            if (fm.getType() == FieldType.OBJECT) {
                continue;
            }
            if (isSubFieldPath(e.getKey())) {
                continue;
            }
            props.put(e.getKey(), fm.toMap(true));
        }
        root.put("properties", props);
        return root;
    }

    private boolean isSubFieldPath(String path) {
        int dot = path.lastIndexOf('.');
        while (dot > 0) {
            String parent = path.substring(0, dot);
            FieldMapping p = fields.get(parent);
            if (p != null && p.getSubFields().containsKey(path.substring(dot + 1))) {
                return true;
            }
            dot = path.lastIndexOf('.', dot - 1);
        }
        return false;
    }

    /** 返回字段的可索引文档值路径集合（含 multi-fields）。 */
    public List<Map.Entry<String, FieldMapping>> leafFields() {
        List<Map.Entry<String, FieldMapping>> out = new ArrayList<>();
        for (Map.Entry<String, FieldMapping> e : fields.entrySet()) {
            if (e.getValue().getType() != FieldType.OBJECT) {
                out.add(e);
            }
        }
        return out;
    }
}
