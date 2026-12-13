package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** 评测运行列表项。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalRunVO {

    private Long id;
    private Long datasetId;
    private String datasetName;
    private Long kbId;
    private String kbName;
    private String name;
    private String state;
    private Integer progress;
    private Integer totalCases;
    private Double hitRateAt5;
    /** hitRateAt5 对应的指标口径：CONTENT（内容级/文本命中）/ CHUNK / DOCUMENT */
    private String hitRateLevel;
    private Long avgMs;
    private Long totalMs;

    private Boolean isRelease;
    private String versionLabel;

    /** 该运行作为基线时的基线 ID 与名称 */
    private Long baselineId;
    private String baselineName;
    private Boolean isDefaultBaseline;

    /** 当前运行 Hit Rate@5 与默认基线运行 Hit Rate@5 的差值 */
    private Double deltaHitRateAt5;

    private String createdBy;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
}
