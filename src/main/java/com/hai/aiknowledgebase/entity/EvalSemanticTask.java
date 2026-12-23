package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 评测语义评分任务（RAGAS 侧车，异步执行）。
 *
 * <p>语义分数只作观察指标，不参与加权总分与回归门禁；
 * 判官模型与提示词指纹随任务记录，跨版本分数不可比。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("eval_semantic_task")
public class EvalSemanticTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long runId;
    private Long datasetId;
    private Long kbId;

    /** PENDING / RUNNING / SUCCESS / FAILED / CANCELED */
    private String state;

    private Integer totalCases;
    private Integer processedCases;
    private Integer scoredCases;
    private Integer skippedCases;
    private Integer failedCases;

    private String judgeModel;
    private String judgeVersion;
    private String promptHash;
    private String ragasVersion;

    private String errorMessage;

    private Long createdBy;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
}
