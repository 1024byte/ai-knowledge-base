package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 语义评分结果视图。
 *
 * <p>语义分数是独立观察指标，不参与加权总分；
 * 与基线对比前会校验判官模型、提示词指纹与 ragas 版本是否一致。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalSemanticResultVO {

    /** 参数开关，false 时前端只展示提示 */
    private Boolean enabled;

    private Long taskId;

    /** NONE / PENDING / RUNNING / SUCCESS / FAILED / CANCELED */
    private String state;

    private Integer totalCases;
    private Integer processedCases;
    private Integer scoredCases;
    private Integer skippedCases;
    private Integer failedCases;

    /**
     * 因缺少标准答案被排除在语义均值之外的 Case 数。
     *
     * <p>口径：正样本、未被拒答、执行成功但没有参考答案。这些 Case 不能进入答案类指标
     * 的分母（否则会被当作 0 分压低均值），必须在汇总里显式标注。</p>
     */
    private Integer missingReferenceCases;

    /** 覆盖率 = 评分成功 Case / 应评 Case */
    private Double coverage;

    private String judgeModel;
    private String judgeVersion;
    /** 旧口径 16 位摘要，仅保留展示 */
    private String promptHash;
    /** 64 位判官提示词指纹：与基线一致才允许对比 */
    private String promptFingerprint;
    /** 指纹口径版本，如 prompt-v2；版本不同即视为不可比 */
    private String fingerprintVersion;
    /** 覆写层版本快照：prompt key → 版本号 */
    private Map<String, String> judgePromptVersions;
    private String ragasVersion;
    private String errorMessage;

    private List<MetricAvg> metrics;

    /** 逐 Case 明细：定位是哪条 Case 拉低了均值、错在哪个指标 */
    private List<CaseScore> cases;

    /** 与默认基线的对比；无可比数据时为空 */
    private List<MetricDiff> baselineMetrics;

    private Boolean comparable;
    private String compareHint;

    private LocalDateTime createdAt;
    private LocalDateTime finishedAt;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetricAvg {
        private String key;
        private String label;
        private Double avg;
        private Integer count;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetricDiff {
        private String key;
        private String label;
        private Double current;
        private Double baseline;
        private Double diff;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CaseScore {
        /** 评测 Case ID（eval_case.id） */
        private Long caseId;
        /** Case 问题原文，便于直接定位 */
        private String query;
        /** 指标键 → 分数；未返回有效分数的指标不出现 */
        private Map<String, Double> scores;
        /** 该 Case 的失败原因（判官报错、全部指标无有效分数等） */
        private String error;
    }
}
