package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** 语义评分逐 Case 逐指标结果（长表，便于后续扩展新指标）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("eval_run_semantic_case")
public class EvalRunSemanticCase {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;
    private Long runId;
    private Long caseId;

    /** faithfulness / answer_relevancy / factual_correctness / context_precision / context_recall */
    private String metric;

    private Double score;

    private String detail;

    private LocalDateTime createdAt;
}
