package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 多 Run 消融对比报告，所有结论均由确定性指标与配置差异计算。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalAblationVO {

    private Long datasetId;
    private String datasetName;
    private Long baselineRunId;
    private Integer sampleSize;
    private Integer minSampleSize;
    private Double noiseThreshold;

    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    @Builder.Default
    private List<RunItem> runs = new ArrayList<>();

    @Builder.Default
    private List<Transition> transitions = new ArrayList<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RunItem {
        private Long runId;
        private String name;
        private LocalDateTime createdAt;
        private EvalRunConfig configSnapshot;
        private String rerankModel;
        private Integer sampleSize;
        private Map<String, MetricValue> metrics;
        private CaseDiff caseDiff;
    }

    /** 单个指标相对基线的值；比值指标的 delta 单位为小数，前端展示为百分点。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetricValue {
        private Double current;
        private Double baseline;
        private Double delta;
        private String unit;
        private Boolean noisy;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Transition {
        private Long fromRunId;
        private Long toRunId;
        private String fromRunName;
        private String toRunName;
        private String metricLevel;
        private String description;
        private Boolean clean;
        private String attribution;

        @Builder.Default
        private List<ConfigChange> configChanges = new ArrayList<>();
        private Map<String, Double> metricDeltas;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConfigChange {
        private String key;
        private String label;
        private String fromValue;
        private String toValue;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CaseDiff {
        private String metricLevel;
        private Integer improved;
        private Integer regressed;
        private Integer unchanged;
        private Integer added;
        private Integer missing;

        @Builder.Default
        private List<CaseChange> improvedCases = new ArrayList<>();
        @Builder.Default
        private List<CaseChange> regressedCases = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CaseChange {
        private Long caseId;
        private String query;
        private Integer baselineRank;
        private Integer currentRank;
    }
}
