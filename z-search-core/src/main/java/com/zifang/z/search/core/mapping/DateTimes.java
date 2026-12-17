package com.zifang.z.search.core.mapping;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/** 日期解析：ISO-8601 / epoch_millis / epoch_second / 常见本地日期格式。 */
public final class DateTimes {
    private static final List<DateTimeFormatter> LOCAL_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd")
    );

    private DateTimes() {
    }

    public static Long parse(Object raw, String format) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number) {
            long n = ((Number) raw).longValue();
            if (format != null && format.contains("epoch_second")) {
                return n * 1000L;
            }
            return n;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return null;
        }
        if (format != null && format.contains("epoch_second")) {
            try {
                return (long) Math.round(Double.parseDouble(s) * 1000.0);
            } catch (NumberFormatException ignored) {
                // fall through to date parsing
            }
        }
        if (s.matches("-?\\d+")) {
            return Long.parseLong(s);
        }
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(s).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
        }
        if (format != null && !format.isEmpty()) {
            for (String f : format.split("\\|\\|")) {
                String trimmed = f.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("epoch_") || trimmed.equals("strict_date_optional_time")) {
                    continue;
                }
                try {
                    DateTimeFormatter fmt = DateTimeFormatter.ofPattern(trimmed);
                    if (trimmed.contains("H") || trimmed.contains("m") || trimmed.contains("s")) {
                        return LocalDateTime.parse(s, fmt).toInstant(ZoneOffset.UTC).toEpochMilli();
                    }
                    return LocalDate.parse(s, fmt).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
                } catch (Exception ignored) {
                }
            }
        }
        for (DateTimeFormatter fmt : LOCAL_FORMATS) {
            try {
                if (s.length() <= 10) {
                    return LocalDate.parse(s, fmt).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
                }
                return LocalDateTime.parse(s, fmt).toInstant(ZoneOffset.UTC).toEpochMilli();
            } catch (DateTimeParseException ignored) {
            }
        }
        return null;
    }

    public static boolean looksLikeDate(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (!t.matches("\\d{4}-\\d{2}-\\d{2}([T ].*)?")) {
            return false;
        }
        return parse(t, null) != null;
    }
}
