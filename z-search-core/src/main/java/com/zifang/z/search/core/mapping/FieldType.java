package com.zifang.z.search.core.mapping;

import java.util.Locale;

public enum FieldType {
    TEXT, KEYWORD, LONG, INTEGER, DOUBLE, FLOAT, BOOLEAN, DATE, OBJECT;

    public static FieldType parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return TEXT;
        }
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "text":
            case "string":
                return TEXT;
            case "keyword":
            case "ip":
                return KEYWORD;
            case "long":
            case "unsigned_long":
                return LONG;
            case "integer":
            case "short":
            case "byte":
                return INTEGER;
            case "double":
            case "scaled_float":
                return DOUBLE;
            case "float":
            case "half_float":
                return FLOAT;
            case "boolean":
                return BOOLEAN;
            case "date":
            case "date_nanos":
                return DATE;
            case "object":
            case "nested":
                return OBJECT;
            default:
                throw new IllegalArgumentException("不支持的字段类型: " + raw);
        }
    }

    public boolean isNumeric() {
        return this == LONG || this == INTEGER || this == DOUBLE || this == FLOAT;
    }

    public String esName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
