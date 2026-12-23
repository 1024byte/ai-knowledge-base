package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** 运行 Case 明细（列表不携带 resultSnapshot）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalRunCaseVO {

    private Long id;
    private Long caseId;
    private String query;
    private List<String> tags;
    private List<Long> relevantDocumentIds;
    private List<Long> relevantChunkIds;
    private String hitLevel;
    private Boolean hit;
    private Integer firstHitRank;
    private Map<String, Boolean> hitAtK;
    private Double recallAt5;
    private Double ndcgAt10;
    private Double mrr;
    private Boolean chunkHit;
    private Integer chunkFirstHitRank;
    private Map<String, Boolean> chunkHitAtK;
    private Double chunkRecallAt5;
    private Double chunkNdcgAt10;
    private Double chunkMrr;
    private Boolean contentHit;
    private Integer contentFirstHitRank;
    private Map<String, Boolean> contentHitAtK;
    private Double contentRecallAt5;
    private Double contentNdcgAt10;
    private Double contentMrr;
    /** 是否触发系统级拒答 */
    private Boolean refused;
    /** 拒答原因 */
    private String refusalReason;
    /** 是否为负样本 Case（tags 含 no-answer，不参与检索指标统计） */
    private Boolean negative;
    private Long totalMs;
    /** 分阶段耗时：改写 / 向量召回 / 关键词召回 / 重排，未启用为 null */
    private Long rewriteMs;
    private Long vectorMs;
    private Long bm25Ms;
    private Long rerankMs;
    private String rewritePath;
    private String rewrittenQuery;
    private String errorMessage;
}
