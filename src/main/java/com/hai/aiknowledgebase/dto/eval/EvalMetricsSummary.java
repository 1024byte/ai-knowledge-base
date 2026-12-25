package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 评测运行汇总指标。
 *
 * <p>仅统计成功 Case；K 集合固定为 {"1","3","5","10"}，NDCG 输出 @5 / @10。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalMetricsSummary {

    /** 文档级指标，覆盖全部成功 Case */
    private Map<String, Double> hitRate;
    private Map<String, Double> recall;
    private Map<String, Double> precision;
    private Double mrr;
    private Map<String, Double> ndcg;

    /** 切片级指标，仅统计有 relevantChunkIds 的成功 Case */
    private Map<String, Double> chunkHitRate;
    private Map<String, Double> chunkRecall;
    private Map<String, Double> chunkPrecision;
    private Double chunkMrr;
    private Map<String, Double> chunkNdcg;

    /** 切片级标注覆盖情况 */
    private Integer chunkAnnotatedCount;
    private Integer documentLevelCount;

    /**
     * 内容级指标（多标签 + 子串匹配），仅统计有证据切片标注的成功 Case。
     * 与切片级并行展示：切片级要求 chunk_id 精确相等，内容级允许命中重叠副本。
     */
    private Map<String, Double> contentHitRate;
    private Map<String, Double> contentRecall;
    private Map<String, Double> contentPrecision;
    private Double contentMrr;
    private Map<String, Double> contentNdcg;

    /** 拒答评估：负样本 Case 数（tags 含 no-answer） */
    private Integer negativeCaseCount;
    /** 拒答评估：负样本中被正确拒答的 Case 数 */
    private Integer negativeRefusedCount;
    /** 拒答评估：正样本中被误拒的 Case 数 */
    private Integer falseRefusalCount;
    /** 拒答准确率 = negativeRefusedCount / negativeCaseCount */
    private Double refusalAccuracy;
    /** 误拒率 = falseRefusalCount / 正样本数 */
    private Double falseRefusalRate;
    /** 拒答评估：参与统计的拒答样本数（负样本 + 正样本） */
    private Integer refusalEvaluatedCount;

    /** 成功 Case 平均耗时（含改写） */
    private Long avgMs;
    private Long p50Ms;
    private Long p95Ms;

    /** 分阶段耗时：key 为 rewrite / vector / bm25 / rerank，未启用的阶段不出现 */
    private Map<String, Long> stageAvgMs;
    private Map<String, Long> stageP50Ms;
    private Map<String, Long> stageP95Ms;

    /** 按题型聚合：key 为题型（fact/process/...），未分类为 UNCLASSIFIED */
    private Map<String, EvalCaseTypeMetrics> caseTypeMetrics;

    /** 实际发生有效改写的 Case 占比 */
    private Double rewriteEffectiveRate;

    /** LLM 改写回退到原始查询的 Case 占比 */
    private Double rewriteFallbackRate;

    /** 改写路径分布：NONE / L1_RULE / LLM_REWRITE / LLM_FALLBACK */
    private Map<String, Double> rewritePathDistribution;

    private Integer successCount;
    private Integer failedCount;
}
