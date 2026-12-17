package com.zifang.z.search.core.query;

import com.zifang.z.search.core.index.IndexData;

import java.util.Map;
import java.util.Set;

/** 查询 AST 节点：求值返回 docId -> score；collectTerms 供高亮收集命中词项。 */
public interface QueryNode {
    Map<Integer, Float> evaluate(EvalContext ctx);

    default void collectTerms(Map<String, Set<String>> fieldTerms, IndexData index) {
    }
}
