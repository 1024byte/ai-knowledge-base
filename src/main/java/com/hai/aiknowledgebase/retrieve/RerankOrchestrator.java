package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.model.RerankResult;
import com.hai.aiknowledgebase.model.Reranker;
import com.hai.aiknowledgebase.service.ChineseTokenizerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <h2>Rerank 编排器（降权 / 过滤 / 重排）</h2>
 *
 * <p>收敛生产链路、召回测试链路与评测链路共用的事后处理逻辑：</p>
 * <ul>
 *   <li>{@link #rerank}：调用 Cross-Encoder 精排并用精排分替换原始分</li>
 *   <li>{@link #filterByMinScore}：按分数阈值过滤，全部剔除时降级保留</li>
 *   <li>{@link #filterByExcludeKeywords}：排除关键词分词精确匹配过滤</li>
 *   <li>{@link #reorderByRawScore}：跨库合并后按原始向量/BM25 分重排</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RerankOrchestrator {

    /** 精排提供者（本地 ONNX / 云端 DashScope 按配置分发） */
    private final Reranker reranker;

    /** 中文分词服务，用于排除关键词的词级精确匹配（避免子串误杀） */
    private final ChineseTokenizerService tokenizerService;

    /**
     * <h3>Cross-Encoder 精排</h3>
     *
     * <p>对候选片段 (query, doc) 联合编码精排，并用精排分替换原始分数
     * （不保留 vectorScore / bm25Score，与重构前行为一致）。</p>
     *
     * @param query      用户查询文本
     * @param candidates 待精排的候选片段
     * @return 按精排分排列的结果列表
     */
    public List<RankedResult> rerank(String query, List<RankedResult> candidates) {
        return rerank(query, candidates, 0, 0);
    }

    /**
     * <h3>Cross-Encoder 精排（支持按作用域覆盖候选上限与超时）</h3>
     *
     * @param maxDocs   单次精排最大候选数，≤0 时使用 yml 兜底配置
     * @param timeoutMs 单次精排超时时间（毫秒），≤0 时使用 yml 兜底配置
     */
    public List<RankedResult> rerank(String query, List<RankedResult> candidates,
                                     int maxDocs, long timeoutMs) {
        List<String> docTexts = candidates.stream()
                .map(r -> r.getSegment().text())
                .collect(Collectors.toList());

        List<RerankResult> rerankResults =
                reranker.rerank(query, docTexts, candidates.size(), maxDocs, timeoutMs);

        List<RankedResult> reranked = new ArrayList<>();
        for (RerankResult rr : rerankResults) {
            RankedResult original = candidates.get(rr.getIndex());
            reranked.add(new RankedResult(original.getSegment(), rr.getScore()));
        }
        return reranked;
    }

    /**
     * <h3>Rerank 分数阈值过滤</h3>
     *
     * <p>剔除分数低于阈值的片段，避免噪音进入 LLM 上下文；
     * 若剔除后为空则降级保留原始结果。</p>
     *
     * @param results  待过滤的结果（已按分数降序）
     * @param minScore 最低分数阈值
     * @return 过滤后的结果列表
     */
    public List<RankedResult> filterByMinScore(List<RankedResult> results, double minScore) {
        int beforeFilter = results.size();
        List<RankedResult> filtered = results.stream()
                .filter(r -> r.getScore() >= minScore)
                .collect(Collectors.toList());
        if (filtered.isEmpty() && beforeFilter > 0) {
            log.warn("分数阈值过滤剔除了所有片段({} -> 0)，降级保留全部", beforeFilter);
            filtered = results;
        }
        log.info("分数阈值过滤: {} -> {} 个片段 (阈值={})", beforeFilter, filtered.size(),
                String.format("%.2f", minScore));
        return filtered;
    }

    /**
     * <h3>排除关键词过滤</h3>
     *
     * <p>对片段分词后精确匹配排除词（避免子串误杀，如排除"Java"误杀"JavaScript"）。
     * 若过滤后结果为空，则降级保留原始结果，避免全部剔除导致无内容可返回。</p>
     *
     * @param results         待过滤的检索结果
     * @param excludeKeywords 排除关键词列表（null/空 表示不过滤）
     * @return 过滤后的结果列表
     */
    public List<RankedResult> filterByExcludeKeywords(List<RankedResult> results, List<String> excludeKeywords) {
        if (excludeKeywords == null || excludeKeywords.isEmpty() || results.isEmpty()) {
            return results;
        }
        int beforeFilter = results.size();
        List<RankedResult> filtered = results.stream()
                .filter(rr -> {
                    String text = rr.getSegment().text();
                    List<String> segTokens = tokenizerService.tokenize(text, true);
                    Set<String> tokenSet = new HashSet<>(segTokens);
                    for (String exclude : excludeKeywords) {
                        if (tokenSet.contains(exclude)) {
                            return false;
                        }
                    }
                    return true;
                })
                .collect(Collectors.toList());

        // 降级：过滤后结果为空，保留原始结果并记录警告
        if (filtered.isEmpty() && beforeFilter > 0) {
            log.warn("排除关键词过滤导致所有片段被剔除({} -> 0)，降级保留原始结果", beforeFilter);
            return results;
        }
        log.info("排除关键词过滤: {} -> {} 个片段", beforeFilter, filtered.size());
        return filtered;
    }

    /**
     * <h3>跨库重排（Rerank 关闭时）：按原始分重排并重指 score</h3>
     *
     * <p>跨库合并后绝不能用 RRF 融合分做最终排序，否则不同知识库的片段会被 RRF 分
     * 混排，掩盖真实的向量相似度差距。本方法按原始向量相似度 {@code vectorScore} 降序，
     * 无向量分时回退 BM25 分 {@code bm25Score}，两者皆无则回退原 {@code score}；
     * 并把 {@code score} 重指为实际排序值，确保后续降权内部重新 sort 时使用的是真实相似度而非 RRF 分。</p>
     *
     * @param results 待重排的检索结果（已携带 vectorScore / bm25Score）
     * @return 重排后的结果列表，score 已重指为排序依据值
     */
    public List<RankedResult> reorderByRawScore(List<RankedResult> results) {
        return results.stream()
                .map(r -> {
                    double sortValue = (r.getVectorScore() != null)
                            ? r.getVectorScore()
                            : (r.getBm25Score() != null ? r.getBm25Score() : r.getScore());
                    return new RankedResult(
                            r.getSegment(), sortValue, r.getVectorScore(), r.getBm25Score());
                })
                .sorted((a, b) -> Double.compare(b.getScore(), a.getScore()))
                .collect(Collectors.toList());
    }
}
