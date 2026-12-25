package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 按题型聚合的指标。
 *
 * <p>只统计参与检索指标的正样本；负样本（no-answer）计入拒答统计，不出现在题型分布中。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalCaseTypeMetrics {

    /** 参与统计的 Case 数 */
    private Integer caseCount;

    private Map<String, Double> hitRate;
    private Map<String, Double> recall;
    private Double mrr;
    private Map<String, Double> ndcg;
    private Long avgMs;
}
