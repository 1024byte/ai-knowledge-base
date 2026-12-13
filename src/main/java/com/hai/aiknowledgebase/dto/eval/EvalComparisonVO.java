package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** 当前运行与基线的对比报告。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalComparisonVO {

    private Long currentRunId;
    private Long baselineId;
    private Long baselineRunId;
    private String baselineName;

    private Boolean comparable;

    /** NO_DEFAULT_BASELINE / BASELINE_NOT_COMPARABLE 等 */
    private String reason;

    /** IMPROVED / STABLE / DEGRADED / UNKNOWN */
    private String verdict;
    private String verdictText;

    private Double score;
    private Boolean hasCriticalRegression;

    /** 参与比较的有效样本量：切片级口径下为已标注切片且成功的 Case 数 */
    private Integer sampleSize;

    /** HIGH / MEDIUM / LOW */
    private String confidence;

    /** DOCUMENT / CHUNK / CONTENT：本次对比实际采用的口径 */
    private String metricLevel;

    /** 对照口径：CONTENT 时为 CHUNK，CHUNK 时为 DOCUMENT，DOCUMENT 时为空 */
    private String diagnosticLevel;

    /** 当前运行的切片标注覆盖率，0~1，缺切片标注时为 0 */
    private Double chunkCoverage;

    /** 当前运行中带切片标注的成功 Case 数 */
    private Integer chunkAnnotatedCount;

    /** 当前运行中按文档级统计的成功 Case 数 */
    private Integer documentLevelCount;

    /** 文档级对照指标，仅用于诊断归因，不参与结论与优先级计算 */
    @Builder.Default
    private List<EvalMetricDiffVO> documentMetrics = new ArrayList<>();

    /** 阶段耗时对比：改写 / 向量召回 / 关键词召回 / 重排，仅用于定位性能变化来源 */
    @Builder.Default
    private List<EvalMetricDiffVO> stageMetrics = new ArrayList<>();

    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    @Builder.Default
    private List<EvalMetricDiffVO> metrics = new ArrayList<>();

    @Builder.Default
    private List<EvalPriorityVO> priorities = new ArrayList<>();

    private EvalCaseDiffVO caseDiff;
}
