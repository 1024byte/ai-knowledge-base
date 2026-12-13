package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

/** 趋势图单点。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalTrendPointVO {

    private Long runId;
    private String name;
    private String versionLabel;
    private Boolean isRelease;
    private Boolean isBaseline;
    private LocalDateTime finishedAt;

    /** 该点采用的指标口径：DOCUMENT / CHUNK，用于识别趋势断点 */
    private String metricLevel;

    private Map<String, Double> metrics;
}
