package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 查询改写结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QueryRewriteResult {

    /** 进入改写链路前的原始查询（纠错前） */
    private String originalQuery;

    /** 改写后的主查询（用于向量检索） */
    private String rewrittenQuery;

    /** 实际参与召回的查询列表：主查询在前，子查询在后 */
    private List<String> retrievalQueries;

    /** 扩展的关键词列表（用于 BM25 精确匹配） */
    private List<String> expandKeywords;

    /** 排除关键词列表（用于检索过滤，如"不要XX"） */
    private List<String> excludeKeywords;

    /** 置信度 0.0-1.0，用于决定是否降级或跳过后续层级 */
    private double confidence;

    /** 命中的改写路径 */
    private RewritePath path;

    /** 任务分解子查询（LLM 改写时可能产生多个子查询） */
    private List<String> subQueries;

    /** 是否触发漂移校验拦截 */
    private boolean driftBlocked;

    /** 命中的改写策略（路由分类结果） */
    private RewriteStrategyEnum strategy;

    /** 检索质量评分（0.0-1.0），仅检索后回填，默认 -1 表示未评估 */
    private double retrievalQuality;

    /** LLM 回退原因：LLM_TIMEOUT / EMPTY_RESPONSE / LOW_FIDELITY / ANSWER_STYLE_OUTPUT 等 */
    private String fallbackReason;

    /** 是否发生了实质性改写：主查询变化或产生了子查询 */
    private boolean effectiveRewrite;

    /** 是否发生了实质性的改写 */
    public boolean isRewritten() {
        return rewrittenQuery != null && !rewrittenQuery.isEmpty() && path != RewritePath.NONE;
    }

    /** 是否产生了可用于多查询召回的子查询 */
    public boolean hasSubQueries() {
        return subQueries != null && !subQueries.isEmpty();
    }
}