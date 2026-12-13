package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 趋势分析响应。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalTrendVO {

    private Long datasetId;
    private Long baselineRunId;
    private String configHash;

    /** DOCUMENT / CHUNK / CONTENT：本次趋势统一采用的口径 */
    private String metricLevel;

    /** 因缺少同口径数据被剔除的历史运行数（例如老运行没有内容级指标） */
    private Integer filteredRuns;

    @Builder.Default
    private List<EvalTrendPointVO> points = new ArrayList<>();

    /** 指标键 -> 首末值汇总 */
    @Builder.Default
    private Map<String, Summary> summary = new LinkedHashMap<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Summary {

        private Double first;
        private Double latest;
        private Double delta;

        /** UP / DOWN / FLAT / UNKNOWN */
        private String trend;
    }
}
