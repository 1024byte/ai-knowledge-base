package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 单指标对比差异。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalMetricDiffVO {

    private String key;
    private String label;
    private Double current;
    private Double baseline;
    private Double diff;

    /** 基线为 0 或缺失时为 null */
    private Double changeRate;

    /** UP / DOWN / FLAT / UNKNOWN */
    private String direction;

    /** HIGHER / LOWER / NEUTRAL */
    private String betterWhen;

    /** RATIO / MS */
    private String unit;

    /** 该行取值所用口径：DOCUMENT / CHUNK */
    private String level;

    private Boolean anomaly;
}
