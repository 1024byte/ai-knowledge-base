package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/** 评测基线列表项。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalBaselineVO {

    private Long id;
    private Long datasetId;
    private String datasetName;
    private Long runId;
    private String runName;
    private String versionLabel;
    private String name;
    private String remark;
    private List<String> tags;
    private String source;
    private String status;
    private Boolean isDefault;
    private String createdBy;
    private LocalDateTime createdAt;

    /** 基线关键指标摘要，便于列表直接展示 */
    private Double hitRateAt5;
    private Double mrr;
    private Double ndcgAt10;
    private Long avgMs;
}
