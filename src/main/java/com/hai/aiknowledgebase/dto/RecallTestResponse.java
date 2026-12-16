package com.hai.aiknowledgebase.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 召回测试响应
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RecallTestResponse {

    /** 回显本次测试问题 */
    private String query;

    /** 本次检索策略 */
    private String strategy;

    /** 实际用于检索的查询（改写开启时为改写结果，否则等于 query） */
    private String rewrittenQuery;

    /** 本次是否执行了查询改写流程 */
    private Boolean rewriteApplied;

    /** 查询改写耗时（毫秒），未执行为 null */
    private Long rewriteMs;

    /** 命中的改写路径：LLM_REWRITE / L1_RULE / NONE */
    private String rewritePath;

    /** 改写置信度（保真度）0.0~1.0，未执行为 0 */
    private Double rewriteConfidence;

    /** 改写产出的子查询（仅展示，本次未展开检索） */
    @Builder.Default
    private List<String> rewriteSubQueries = new ArrayList<>();

    /** 改写产出的排除关键词（已合并进本次检索过滤） */
    @Builder.Default
    private List<String> rewriteExcludeKeywords = new ArrayList<>();

    /** 进入改写链路前的原始查询 */
    private String originalQuery;

    /** 命中的改写策略：DIRECT / RESOLVE_ONLY / SIMPLE_REWRITE */
    private String rewriteStrategy;

    /** 是否发生了实质性改写并影响了检索 query */
    private Boolean rewriteEffective;

    /** LLM 回退原因，未回退为 null */
    private String fallbackReason;

    /** 实际参与召回的查询列表：主查询在前，子查询在后 */
    @Builder.Default
    private List<String> retrievalQueries = new ArrayList<>();

    /** 总耗时（毫秒） */
    private Long totalMs;

    /** 向量检索耗时（毫秒），仅 hybrid 时有值 */
    private Long vectorMs;

    /** BM25 检索耗时（毫秒），仅 hybrid 时有值 */
    private Long bm25Ms;

    /** BM25 原始候选数（Top-K 截断后、阈值过滤前）；多查询未展开分路时为 null */
    private Integer rawBm25Count;

    /** BM25 相对分数阈值过滤后的候选数；多查询未展开分路时为 null */
    private Integer bm25FilteredCount;

    /** Rerank 重排序耗时（毫秒），未开启 Rerank 时为 null */
    private Long rerankMs;

    /** 本次是否实际执行了 Rerank 精排（候选为空或未开启时为 false） */
    private Boolean rerankApplied;

    /** 本次实际生效的精排候选上限（请求覆盖 > 参数管理 > yml） */
    private Integer rerankMaxDocs;

    /** 本次实际生效的精排候选数（请求覆盖 > 参数管理 > 0=不限制）；开启 Rerank 时决定结果条数上限 */
    private Integer candidateCount;

    /** 漏斗生效值回显：召回 / 候选池 / 安全上限 / 送入精排 / 精排输出 / topN / 最终条数 / 被哪道闸门截断 */
    private RetrievalLimits retrievalLimits;

    /** 本次实际生效的分数口径：cosine / bm25_normalized / rrf / rerank_logits */
    private String scoreType;

    /** BM25 分词结果，vector 策略为空数组 */
    private List<String> tokens;

    /** 三路召回结果 */
    private Results results;

    /** 父块视图：按父块把最终结果分组，仅 includeParentView=true 时有值 */
    @Builder.Default
    private List<ParentGroup> parentGroups = new ArrayList<>();

    /** 未归属任何父块的命中切片数，仅父块视图开启时有意义 */
    @Builder.Default
    private Integer parentViewUngrouped = 0;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Results {

        /** 融合结果（RRF 排序），仅 hybrid 时有值 */
        @Builder.Default
        private List<RecallResultItem> fusion = new ArrayList<>();

        /** 向量召回结果，hybrid / vector 时有值 */
        @Builder.Default
        private List<RecallResultItem> vector = new ArrayList<>();

        /** BM25 召回结果，hybrid / bm25 时有值 */
        @Builder.Default
        private List<RecallResultItem> bm25 = new ArrayList<>();

        /** 重排结果列表，enableRerank=true 且候选非空时有值，否则为空数组 */
        @Builder.Default
        private List<RecallResultItem> rerank = new ArrayList<>();

        /**
         * 最终结果：指向实际生效的那一路。
         * <p>Rerank 生效时为 rerank；hybrid 未精排时为 fusion；单路未精排时为对应单路。</p>
         */
        @JsonProperty("final")
        @Builder.Default
        private List<RecallResultItem> finalResults = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecallResultItem {

        /** 片段 ID（真实 DB 主键） */
        private Long chunkId;

        /** 文档 ID */
        private Long documentId;

        /** 来源文档名（含扩展名） */
        private String source;

        /** 所属知识库名称 */
        private String kbName;

        /** 片段文本内容 */
        private String content;

        /** 得分：fusion 为 RRF 分数，vector/bm25 为相似度（0~1） */
        private Double score;

        /** 向量召回排名，仅 fusion 列表填充，单路未命中为 null */
        private Integer vectorRank;

        /** BM25 召回排名，仅 fusion 列表填充，单路未命中为 null */
        private Integer bm25Rank;

        /** Rerank 精排得分（Cross-Encoder 输出，非 0~1 相似度） */
        private Double rerankScore;

        /** 粗排排名（原 RRF/fusion 排名，1-based） */
        private Integer coarseRank;

        /** 精排排名（Rerank 后排名，1-based） */
        private Integer rerankRank;
    }

    /**
     * 父块分组：命中切片按所属父块聚合，并列出同父块下未被召回的兄弟切片。
     * <p>用于回答「答案是否被切散在相邻片段里、只召回了其中一块」。</p>
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ParentGroup {

        /** 父块主键 */
        private Long parentChunkId;

        /** 父块在文档内的序号（从 0 开始），父块记录缺失时为 null */
        private Integer parentIndex;

        /** 父块标题路径，如 "第一章 > 1.1 概述" */
        private String contextPrefix;

        /** 父块 Token 估算值，父块记录缺失时为 null */
        private Integer tokenCount;

        /** 所属文档 ID */
        private Long documentId;

        /** 来源文档名（含扩展名） */
        private String source;

        /** 该父块被召回的切片数 */
        private Integer hitCount;

        /** 该父块下未被召回的兄弟切片数 */
        private Integer siblingCount;

        /** 命中的切片，按最终结果排名升序 */
        @Builder.Default
        private List<ParentHitItem> hits = new ArrayList<>();

        /** 未被召回的兄弟切片，按片段序号升序 */
        @Builder.Default
        private List<SiblingChunkItem> siblings = new ArrayList<>();
    }

    /** 父块视图中的命中切片 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ParentHitItem {

        /** 片段 ID */
        private Long chunkId;

        /** 片段文本内容 */
        private String content;

        /** 该项在最终结果中的得分（口径同 scoreType） */
        private Double score;

        /** 精排得分，未执行精排时为 null */
        private Double rerankScore;

        /** 在最终结果中的排名（1-based） */
        private Integer finalRank;
    }

    /** 父块视图中未被召回的兄弟切片 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SiblingChunkItem {

        /** 片段 ID */
        private Long chunkId;

        /** 片段序号（从 0 开始） */
        private Integer chunkIndex;

        /** 片段文本内容 */
        private String content;

        /** Token 估算值 */
        private Integer tokenCount;

        /** 是否启用：false 表示该片段被人工停用，本身不参与检索 */
        private Boolean enabled;
    }
}