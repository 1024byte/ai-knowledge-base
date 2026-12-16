package com.hai.aiknowledgebase.retrieve;

import java.util.List;

/**
 * <h3>检索分路观测结果</h3>
 *
 * <p>承载向量 / BM25 / 融合 / 精排四路结果及其耗时，供召回测试映射到响应结构。
 * 各路的 {@code score} 口径：向量=余弦相似度(0~1)，BM25=归一化分数(0~1)，
 * 融合=RRF 累加分数，
 * 精排=Cross-Encoder 原始 logits。</p>
 */
public class RetrievalTrace {
    private final List<RankedResult> vector;
    private final List<RankedResult> bm25;
    private final List<RankedResult> fusion;
    private final List<RerankedResult> rerank;
    private final Long vectorMs;
    private final Long bm25Ms;
    private final Long rerankMs;
    /** BM25 原始候选数（Top-K 截断后、阈值过滤前） */
    private final int rawBm25Count;
    /** 本次是否实际执行了 Rerank 精排（候选非空且精排成功） */
    private final boolean rerankApplied;
    /** 本次实际生效的精排候选上限（请求覆盖 > 参数管理 > 内置默认 15） */
    private final int rerankMaxDocs;
    /** 本次实际生效的精排候选数（请求覆盖 > 参数管理 > 0=不限制） */
    private final int candidateCount;
    /** 本次每路召回条数（召回闸门：topK × 候选池倍数后受候选池上限约束） */
    private final int retrieveTopK;
    /** 本次实际生效的送入精排上限 = min(candidateCount(>0 时), rerankMaxDocs) */
    private final int rerankCandidateLimit;

    public RetrievalTrace(List<RankedResult> vector,
                          List<RankedResult> bm25,
                          List<RankedResult> fusion,
                          List<RerankedResult> rerank,
                          Long vectorMs, Long bm25Ms, Long rerankMs,
                          int rawBm25Count, boolean rerankApplied, int rerankMaxDocs,
                          int candidateCount, int retrieveTopK, int rerankCandidateLimit) {
        this.vector = vector;
        this.bm25 = bm25;
        this.fusion = fusion;
        this.rerank = rerank;
        this.vectorMs = vectorMs;
        this.bm25Ms = bm25Ms;
        this.rerankMs = rerankMs;
        this.rawBm25Count = rawBm25Count;
        this.rerankApplied = rerankApplied;
        this.rerankMaxDocs = rerankMaxDocs;
        this.candidateCount = candidateCount;
        this.retrieveTopK = retrieveTopK;
        this.rerankCandidateLimit = rerankCandidateLimit;
    }

    public List<RankedResult> getVector() { return vector; }
    public List<RankedResult> getBm25() { return bm25; }
    public List<RankedResult> getFusion() { return fusion; }
    public List<RerankedResult> getRerank() { return rerank; }
    public Long getVectorMs() { return vectorMs; }
    public Long getBm25Ms() { return bm25Ms; }
    public Long getRerankMs() { return rerankMs; }
    public int getRawBm25Count() { return rawBm25Count; }
    public boolean isRerankApplied() { return rerankApplied; }
    public int getRerankMaxDocs() { return rerankMaxDocs; }
    public int getCandidateCount() { return candidateCount; }
    public int getRetrieveTopK() { return retrieveTopK; }
    public int getRerankCandidateLimit() { return rerankCandidateLimit; }
}
