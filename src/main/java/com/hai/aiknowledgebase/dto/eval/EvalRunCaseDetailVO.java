package com.hai.aiknowledgebase.dto.eval;

import com.hai.aiknowledgebase.dto.RecallTestResponse;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 单条 Case 详情，含完整召回测试响应（前端复用召回测试结果区组件渲染）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalRunCaseDetailVO {

    private Long id;
    private Long caseId;
    private String query;
    private List<String> tags;
    private List<Long> relevantDocumentIds;
    private List<Long> relevantChunkIds;
    private String hitLevel;
    private Boolean hit;
    private Integer firstHitRank;
    private java.util.Map<String, Boolean> hitAtK;
    private Double recallAt5;
    private Double ndcgAt10;
    private Double mrr;
    private Boolean chunkHit;
    private Integer chunkFirstHitRank;
    private java.util.Map<String, Boolean> chunkHitAtK;
    private Double chunkRecallAt5;
    private Double chunkNdcgAt10;
    private Double chunkMrr;
    private Boolean contentHit;
    private Integer contentFirstHitRank;
    private java.util.Map<String, Boolean> contentHitAtK;
    private Double contentRecallAt5;
    private Double contentNdcgAt10;
    private Double contentMrr;
    private Long totalMs;
    /** 分阶段耗时：改写 / 向量召回 / 关键词召回 / 重排，未启用为 null */
    private Long rewriteMs;
    private Long vectorMs;
    private Long bm25Ms;
    private Long rerankMs;
    private String rewritePath;
    private String rewrittenQuery;
    private String errorMessage;

    private List<Long> retrievedDocumentIds;
    private List<Double> retrievedScores;

    /** 生成层评测：标准答案 */
    private String referenceAnswer;
    /** 生成层评测：模型生成的答案 */
    private String generatedAnswer;

    /** 模型答案的引用映射：[n] → 送入提示词的子切片 */
    private List<EvalAnswerSource> answerSources;

    /** 是否触发系统级拒答 */
    private Boolean refused;
    /** 拒答原因 */
    private String refusalReason;
    /** 是否为负样本 Case（tags 含 no-answer） */
    private Boolean negative;

    /** 完整 RecallTestResponse，结构与召回测试接口一致。 */
    private RecallTestResponse resultSnapshot;
}
