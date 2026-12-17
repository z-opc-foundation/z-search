package com.zifang.z.search.core.analysis;

/** 分析器输出的词元：term + 词位 + 原始文本偏移（用于短语匹配与高亮）。 */
public final class Token {
    private final String term;
    private final int position;
    private final int startOffset;
    private final int endOffset;

    public Token(String term, int position, int startOffset, int endOffset) {
        this.term = term;
        this.position = position;
        this.startOffset = startOffset;
        this.endOffset = endOffset;
    }

    public String getTerm() {
        return term;
    }

    public int getPosition() {
        return position;
    }

    public int getStartOffset() {
        return startOffset;
    }

    public int getEndOffset() {
        return endOffset;
    }

    @Override
    public String toString() {
        return term + "@" + position + "[" + startOffset + "," + endOffset + ")";
    }
}
