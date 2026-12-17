package com.zifang.z.search.core.query;

import com.zifang.z.search.core.index.FieldIndex;
import com.zifang.z.search.core.index.IndexData;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** 查询求值上下文：索引数据 + BM25 打分。 */
public final class EvalContext {
    private final IndexData index;

    public EvalContext(IndexData index) {
        this.index = index;
    }

    public IndexData index() {
        return index;
    }

    public Collection<Integer> allDocIds() {
        return index.getIntToId().keySet();
    }

    public float bm25(String field, String term, int docId) {
        FieldIndex fi = index.existingFieldIndex(field);
        if (fi == null) {
            return 0f;
        }
        Map<Integer, List<Integer>> byDoc = fi.getPostings().get(term);
        if (byDoc == null) {
            return 0f;
        }
        List<Integer> positions = byDoc.get(docId);
        if (positions == null || positions.isEmpty()) {
            return 0f;
        }
        int df = byDoc.size();
        int n = Math.max(1, index.getDocs().size());
        double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
        double tf = positions.size();
        int dl = fi.getDocLengths().getOrDefault(docId, 0);
        int docsWithField = Math.max(1, fi.getDocLengths().size());
        double avgdl = Math.max(1.0, fi.getTotalLength() / (double) docsWithField);
        double k1 = 1.2;
        double b = 0.75;
        double tfNorm = tf * (k1 + 1) / (tf + k1 * (1 - b + b * dl / avgdl));
        return (float) (idf * tfNorm);
    }

    public float idf(String field, String term) {
        FieldIndex fi = index.existingFieldIndex(field);
        if (fi == null) {
            return 1f;
        }
        Map<Integer, List<Integer>> byDoc = fi.getPostings().get(term);
        int df = byDoc == null ? 0 : byDoc.size();
        int n = Math.max(1, index.getDocs().size());
        return (float) Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
    }
}
