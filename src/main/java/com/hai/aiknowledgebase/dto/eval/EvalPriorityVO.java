package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 下降指标的优化优先级建议。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalPriorityVO {

    /** P0 / P1 / P2 */
    private String priority;

    private String metric;
    private String label;
    private String reason;

    /** 建议优先检查的配置项 */
    private String action;
}
