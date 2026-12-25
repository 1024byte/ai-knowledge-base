package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hai.aiknowledgebase.mapper.handler.JsonbHandlers;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/** 评测 Case（含标注的相关文档）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "eval_case", autoResultMap = true)
public class EvalCase {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long datasetId;
    private String query;

    @TableField(value = "relevant_document_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> relevantDocumentIds;

    /** 证据切片；为空时按文档级命中 */
    @TableField(value = "relevant_chunk_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> relevantChunkIds;

    /** 标准答案，用于生成层评测（答案质量评分）；为空时跳过该 Case 的答案生成 */
    private String referenceAnswer;

    /** 题型：fact/process/comparison/multi-hop/negative-statement；空 = 未分类 */
    private String caseType;

    /** 是否已人工确认：自动生成默认 false，未确认的 Case 不参与正式跑批 */
    private Boolean reviewed;

    @TableField(value = "tags", typeHandler = JsonbHandlers.StringList.class)
    private List<String> tags;

    private Integer sortOrder;
    private LocalDateTime createdAt;
    private Integer isDeleted;
}
