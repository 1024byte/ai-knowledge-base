package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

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

    /** 覆盖率 = 评分成功 Case / 应评 Case */
    private Double coverage;

    private String judgeModel;
    private String judgeVersion;
    private String promptHash;
    private String ragasVersion;
    private String errorMessage;

    private List<MetricAvg> metrics;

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
}
