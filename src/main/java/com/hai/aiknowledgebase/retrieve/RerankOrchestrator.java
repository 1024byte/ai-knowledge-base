package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.model.RerankResult;
import com.hai.aiknowledgebase.model.Reranker;
import com.hai.aiknowledgebase.service.ChineseTokenizerService;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /** 参数值读取器：读取精排融合权重等可热更参数 */
    private final ParamValueProvider paramValueProvider;

    /** 精排分与粗排分的默认融合权重（1.0 = 不融合，仅用精排排序） */
    private static final double DEFAULT_FUSION_WEIGHT = 1.0;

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
     * @param maxDocs   单次精排最大候选数，≤0 时使用内置兜底值（与参数管理 rerank.maxDocs 默认一致）
     * @param timeoutMs 单次精排超时时间（毫秒），≤0 时使用 yml 兜底配置
     */
    public List<RankedResult> rerank(String query, List<RankedResult> candidates,
                                     int maxDocs, long timeoutMs) {
        // 最后防线：无论上游传什么，精排候选数都不超过全局硬上限（本地 OOM / 云端计费保护）
        int effectiveMaxDocs = maxDocs > Reranker.MAX_DOCS_LIMIT
                ? Reranker.MAX_DOCS_LIMIT : maxDocs;
        // 精排输入补上标题路径/章节上下文：长文档中答案句脱离标题后主题会漂移，
        // 只喂正文容易被 Cross-Encoder 判为不相关
        List<String> docTexts = candidates.stream()
                .map(this::rerankText)
                .collect(Collectors.toList());

        List<RerankResult> rerankResults =
                reranker.rerank(query, docTexts, candidates.size(), effectiveMaxDocs, timeoutMs);

        List<RankedResult> reranked = new ArrayList<>();
        for (RerankResult rr : rerankResults) {
            RankedResult original = candidates.get(rr.getIndex());
            // 保留原始向量/BM25 分，供精排分融合使用；rerankScore 保留原始 logits 供阈值过滤
            reranked.add(new RankedResult(original.getSegment(), rr.getScore(),
                    original.getVectorScore(), original.getBm25Score(), rr.getScore()));
        }
        return fuseWithCoarseScore(reranked);
    }

    /** 精排输入文本：标题路径 + 正文，缺少标题时退化为正文。 */
    private String rerankText(RankedResult result) {
        String prefix = result.getSegment().metadata().getString("context_prefix");
        if (prefix == null || prefix.isBlank()) {
            return result.getSegment().text();
        }
        return prefix + "\n" + result.getSegment().text();
    }

    /**
     * <h3>精排分与粗排分融合</h3>
     *
     * <p>Cross-Encoder 单点 logits 容易把「答案句夹在大量无关段落中」的正确片段判为低分，
     * 直接用精排分替换排序会强化错误。这里把精排分与召回阶段分（向量优先，缺失回退 BM25）
     * 各自 min-max 归一化后加权融合，权重由 {@code rerank.fusionWeight} 控制（默认 0.7）。</p>
     *
     * <p>{@code score} 写融合分用于最终排序，{@code rerankScore} 保留原始 logits，
     * 保证 {@link #filterByMinScore} 的阈值口径不变。</p>
     */
    private List<RankedResult> fuseWithCoarseScore(List<RankedResult> reranked) {
        if (reranked.size() <= 1) {
            return reranked;
        }
        double weight = paramValueProvider.getDouble("rerank.fusionWeight", DEFAULT_FUSION_WEIGHT);
        weight = Math.max(0.0, Math.min(1.0, weight));
        if (weight >= 0.999) {
            // 默认不融合：保持 Cross-Encoder 原始排序。
            // 粗排分（向量余弦 0~1 与 BM25 原始分并存）尺度不一致，强行 min-max 融合会放大
            // BM25 独有候选的权重，反而把原本靠前的正确片段挤到后面。
            return reranked;
        }

        int size = reranked.size();
        double[] rerankRaw = new double[size];
        double[] coarseRaw = new double[size];
        for (int i = 0; i < size; i++) {
            RankedResult r = reranked.get(i);
            rerankRaw[i] = r.getRerankScore() == null ? r.getScore() : r.getRerankScore();
            Double vectorScore = r.getVectorScore();
            Double bm25Score = r.getBm25Score();
            coarseRaw[i] = vectorScore != null ? vectorScore
                    : (bm25Score != null ? bm25Score : r.getScore());
        }
        double[] rerankNorm = minMaxNormalize(rerankRaw);
        double[] coarseNorm = minMaxNormalize(coarseRaw);

        List<RankedResult> fused = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            RankedResult r = reranked.get(i);
            double score = weight * rerankNorm[i] + (1 - weight) * coarseNorm[i];
            fused.add(new RankedResult(r.getSegment(), score,
                    r.getVectorScore(), r.getBm25Score(), r.getRerankScore()));
        }
        fused.sort(Comparator.comparingDouble(RankedResult::getScore).reversed());
        log.debug("精排融合完成: 权重={}, 候选={}", weight, size);
        return fused;
    }

    /** min-max 归一化到 0~1；全部相等时统一返回 0.5，避免除零。 */
    private double[] minMaxNormalize(double[] values) {
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (double v : values) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        double range = max - min;
        double[] normalized = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            normalized[i] = range <= 0 ? 0.5 : (values[i] - min) / range;
        }
        return normalized;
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
                .filter(r -> scoreForThreshold(r) >= minScore)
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
     * 阈值过滤使用的分数口径：精排过的结果用原始 logits（{@code rerankScore}），
     * 未精排时用当前 score，保证 {@code rerank.minScore} 的语义不因精排融分而改变。
     */
    private double scoreForThreshold(RankedResult result) {
        return result.getRerankScore() != null ? result.getRerankScore() : result.getScore();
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
