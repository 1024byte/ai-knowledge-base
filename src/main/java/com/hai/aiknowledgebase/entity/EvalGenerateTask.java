package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hai.aiknowledgebase.dto.eval.EvalSkippedChunk;
import com.hai.aiknowledgebase.mapper.handler.JsonbHandlers;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 评测 Case 自动生成任务（后台异步执行，前端轮询进度）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "eval_generate_task", autoResultMap = true)
public class EvalGenerateTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long datasetId;

    /** PENDING / RUNNING / SUCCESS / FAILED / CANCELED */
    private String state;

    /** 指定文档；空数组表示该知识库下全部已切片文档 */
    @TableField(value = "document_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> documentIds;

    private Integer chunksPerDoc;
    private Integer questionsPerChunk;

    /** 生成计划快照：answerPolicy；空=全部保留标准答案 */
    @TableField(value = "plan_config", typeHandler = JsonbHandlers.ObjectMap.class)
    private Map<String, Object> planConfig;

    /** 取样后待处理的片段总数 */
    private Integer totalChunks;
    private Integer processedChunks;
    private Integer generatedCount;
    private Integer skippedChunks;

    private Integer totalDocs;
    private Integer skippedDocs;

    /** 被跳过片段明细，供前端弹窗展示「哪条被跳过、为什么」 */
    @TableField(value = "skipped_detail", typeHandler = JsonbHandlers.SkippedChunkList.class)
    private List<EvalSkippedChunk> skippedDetail;

    private String errorMessage;

    private Long createdBy;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
}
