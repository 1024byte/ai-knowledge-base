package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalAnswerSource;
import com.hai.aiknowledgebase.mapper.handler.JsonbHandlers;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 评测运行明细。
 *
 * <p>query / tags / relevantDocumentIds 为执行时快照，
 * 数据集后续修改不影响历史报告。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "eval_run_case", autoResultMap = true)
public class EvalRunCase {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long runId;
    private Long caseId;
    private String query;

    /** 题型快照，用于按题型聚合指标 */
    private String caseType;

    @TableField(value = "tags", typeHandler = JsonbHandlers.StringList.class)
    private List<String> tags;

    @TableField(value = "relevant_document_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> relevantDocumentIds;

    /** 证据切片快照；为空表示该 Case 按文档级口径评测 */
    @TableField(value = "relevant_chunk_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> relevantChunkIds;

    /** DOCUMENT / CHUNK */
    private String hitLevel;

    private Integer sortOrder;

    /** 文档级首个命中排名（1 起，按 chunk 位置），NULL = 未命中 */
    private Integer firstHitRank;

    @TableField(value = "hit_at_k", typeHandler = JsonbHandlers.BooleanMap.class)
    private Map<String, Boolean> hitAtK;

    private Double recallAt5;
    private Double ndcgAt10;
    private Double mrr;

    /** 切片级首个命中排名，仅 hitLevel=CHUNK 时有值 */
    private Integer chunkFirstHitRank;

    @TableField(value = "chunk_hit_at_k", typeHandler = JsonbHandlers.BooleanMap.class)
    private Map<String, Boolean> chunkHitAtK;

    private Double chunkRecallAt5;
    private Double chunkNdcgAt10;
    private Double chunkMrr;

    /** 内容级口径（多标签 + 子串匹配），解决重叠切分导致的假未命中 */
    private Integer contentFirstHitRank;

    @TableField(value = "content_hit_at_k", typeHandler = JsonbHandlers.BooleanMap.class)
    private Map<String, Boolean> contentHitAtK;

    private Double contentRecallAt5;
    private Double contentNdcgAt10;
    private Double contentMrr;

    /** 生成层评测：标准答案快照 */
    private String referenceAnswer;

    /** 生成层评测：模型基于检索上下文生成的答案 */
    private String generatedAnswer;

    /** 模型答案的引用映射：[n] → 送入提示词的子切片，用于核对引用准确性 */
    @TableField(value = "answer_sources", typeHandler = JsonbHandlers.AnswerSourceList.class)
    private List<EvalAnswerSource> answerSources;

    /** 是否触发系统级拒答（检索证据不足） */
    private Boolean refused;

    /** 拒答原因：NO_RESULT / TOO_FEW_EVIDENCE / LOW_RERANK_SCORE / LOW_VECTOR_SCORE */
    private String refusalReason;

    private Long totalMs;
    /** 以下为检索链路分阶段耗时，未开启对应阶段时为空 */
    private Long rewriteMs;
    private Long vectorMs;
    private Long bm25Ms;
    private Long rerankMs;
    private String rewritePath;
    private String rewrittenQuery;

    @TableField(value = "retrieved_document_ids", typeHandler = JsonbHandlers.LongList.class)
    private List<Long> retrievedDocumentIds;

    @TableField(value = "retrieved_scores", typeHandler = JsonbHandlers.DoubleList.class)
    private List<Double> retrievedScores;

    @TableField(value = "result_snapshot", typeHandler = JsonbHandlers.RecallSnapshot.class)
    private RecallTestResponse resultSnapshot;

    private String errorMessage;
    private LocalDateTime createdAt;
}
