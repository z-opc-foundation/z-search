package com.zifang.z.search.core.analysis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 内置分析器注册表。支持：standard / simple / whitespace / keyword / chinese（CJK 二元分词）。
 * 可选同义词表（term -> synonyms）在分词末尾以相同词位追加同义词词元。
 */
public final class AnalyzerRegistry {

    public static final String STANDARD = "standard";
    public static final String SIMPLE = "simple";
    public static final String WHITESPACE = "whitespace";
    public static final String KEYWORD = "keyword";
    public static final String CHINESE = "chinese";

    private AnalyzerRegistry() {
    }

    public static boolean isBuiltIn(String name) {
        return name != null && Set.of(STANDARD, SIMPLE, WHITESPACE, KEYWORD, CHINESE, "default", "cjk").contains(name);
    }

    public static List<Token> analyze(String analyzerName, String text) {
        return analyze(analyzerName, text, null);
    }

    public static List<Token> analyze(String analyzerName, String text, Map<String, List<String>> synonyms) {
        if (text == null || text.isEmpty()) {
            return new ArrayList<>();
        }
        String name = analyzerName == null || analyzerName.isEmpty() ? STANDARD : analyzerName.toLowerCase(Locale.ROOT);
        List<Token> base;
        switch (name) {
            case KEYWORD:
                base = keyword(text);
                break;
            case WHITESPACE:
                base = whitespace(text);
                break;
            case SIMPLE:
                base = alnum(text, true, false);
                break;
            case CHINESE:
            case "cjk":
                base = chinese(text);
                break;
            case STANDARD:
            case "default":
            default:
                if ("default".equals(name)) {
                    base = alnum(text, true, true);
                } else {
                    base = alnum(text, true, true);
                }
                break;
        }
        if (synonyms == null || synonyms.isEmpty()) {
            return base;
        }
        List<Token> expanded = new ArrayList<>(base.size());
        Set<String> seen = new LinkedHashSet<>();
        for (Token t : base) {
            String key = t.getPosition() + ":" + t.getTerm();
            if (seen.add(key)) {
                expanded.add(t);
            }
            List<String> syns = synonyms.get(t.getTerm());
            if (syns != null) {
                for (String s : syns) {
                    if (s == null || s.isEmpty()) {
                        continue;
                    }
                    String st = s.toLowerCase(Locale.ROOT);
                    if (seen.add(t.getPosition() + ":" + st)) {
                        expanded.add(new Token(st, t.getPosition(), t.getStartOffset(), t.getEndOffset()));
                    }
                }
            }
        }
        return expanded;
    }

    private static List<Token> keyword(String text) {
        List<Token> out = new ArrayList<>(1);
        out.add(new Token(text, 0, 0, text.length()));
        return out;
    }

    private static List<Token> whitespace(String text) {
        List<Token> out = new ArrayList<>();
        int pos = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            int start = i;
            while (i < n && !Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i > start) {
                out.add(new Token(text.substring(start, i), pos++, start, i));
            }
        }
        return out;
    }

    /** 字母数字分块：CJK 字符按单字切分，其余字母数字按连续词切分（全部小写）。 */
    private static List<Token> alnum(String text, boolean lower, boolean splitCjk) {
        List<Token> out = new ArrayList<>();
        int pos = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (isCjk(cp)) {
                if (splitCjk) {
                    String s = new String(Character.toChars(cp));
                    if (lower) {
                        s = s.toLowerCase(Locale.ROOT);
                    }
                    out.add(new Token(s, pos++, i, i + charCount));
                    i += charCount;
                } else {
                    int start = i;
                    while (i < n && isCjk(text.codePointAt(i))) {
                        i += Character.charCount(text.codePointAt(i));
                    }
                    String s = text.substring(start, i);
                    if (lower) {
                        s = s.toLowerCase(Locale.ROOT);
                    }
                    out.add(new Token(s, pos++, start, i));
                }
                continue;
            }
            if (Character.isLetterOrDigit(cp)) {
                int start = i;
                StringBuilder sb = new StringBuilder();
                while (i < n) {
                    int c = text.codePointAt(i);
                    if (isCjk(c) || !Character.isLetterOrDigit(c)) {
                        break;
                    }
                    sb.appendCodePoint(c);
                    i += Character.charCount(c);
                }
                String s = sb.toString();
                if (lower) {
                    s = s.toLowerCase(Locale.ROOT);
                }
                out.add(new Token(s, pos++, start, i));
            } else {
                i += charCount;
            }
        }
        return out;
    }

    /** 中文二元分词：ASCII 字母数字按词，CJK 连续段按相邻二元组（长度 1 时退化为单字）。 */
    private static List<Token> chinese(String text) {
        List<Token> out = new ArrayList<>();
        int pos = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (isCjk(cp)) {
                int start = i;
                List<int[]> cps = new ArrayList<>();
                while (i < n && isCjk(text.codePointAt(i))) {
                    int c = text.codePointAt(i);
                    cps.add(new int[]{c, i, i + Character.charCount(c)});
                    i += Character.charCount(c);
                }
                if (cps.size() == 1) {
                    int[] only = cps.get(0);
                    out.add(new Token(new String(Character.toChars(only[0])).toLowerCase(Locale.ROOT),
                            pos++, only[1], only[2]));
                } else {
                    for (int k = 0; k + 1 < cps.size(); k++) {
                        int[] a = cps.get(k);
                        int[] b = cps.get(k + 1);
                        String term = (new String(Character.toChars(a[0])) + new String(Character.toChars(b[0])))
                                .toLowerCase(Locale.ROOT);
                        out.add(new Token(term, pos++, a[1], b[2]));
                    }
                }
                if (i == start) {
                    i += charCount;
                }
                continue;
            }
            if (Character.isLetterOrDigit(cp)) {
                int start = i;
                StringBuilder sb = new StringBuilder();
                while (i < n) {
                    int c = text.codePointAt(i);
                    if (isCjk(c) || !Character.isLetterOrDigit(c)) {
                        break;
                    }
                    sb.appendCodePoint(c);
                    i += Character.charCount(c);
                }
                out.add(new Token(sb.toString().toLowerCase(Locale.ROOT), pos++, start, i));
            } else {
                i += charCount;
            }
        }
        return out;
    }

    public static boolean isCjk(int cp) {
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }

    /** 解析 "a,b=>c,d" 形式的同义词配置（兼容 settings.synonyms 字符串数组）。 */
    public static Map<String, List<String>> parseSynonyms(List<String> rules) {
        Map<String, List<String>> table = new LinkedHashMap<>();
        if (rules == null) {
            return table;
        }
        for (String rule : rules) {
            if (rule == null) {
                continue;
            }
            String[] sides = rule.split("=>");
            if (sides.length != 2) {
                continue;
            }
            List<String> left = splitCsv(sides[0]);
            List<String> right = splitCsv(sides[1]);
            if (left.isEmpty() || right.isEmpty()) {
                continue;
            }
            for (String l : left) {
                List<String> list = table.computeIfAbsent(l, k -> new ArrayList<>());
                for (String r : right) {
                    if (!r.equals(l) && !list.contains(r)) {
                        list.add(r);
                    }
                }
            }
        }
        return table;
    }

    private static List<String> splitCsv(String s) {
        List<String> out = new ArrayList<>();
        for (String p : s.split(",")) {
            String t = p.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }
}
