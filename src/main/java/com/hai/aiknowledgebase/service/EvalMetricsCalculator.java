package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalCaseTypeMetrics;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检索评测指标计算器（纯函数，便于单测）。
 *
 * <h3>口径（详见 docs/EVALUATION_BACKEND_DESIGN.md §6）</h3>
 * <ul>
 *   <li>相关性为二值：检索结果的 documentId 命中标注集合即为相关</li>
 *   <li>首个命中排名按 <b>chunk 位置</b>（1 起）</li>
 *   <li>Recall / Precision 按<b>ID 去重</b>统计；Precision 分母固定为 K（标准 P@K）</li>
 *   <li>NDCG 使用二值增益，DCG 按去重后的首次出现位置，IDCG 取 min(标注数, K)</li>
 *   <li>MRR 截断 @10：首个命中排名超过 10 时记 0</li>
 *   <li>实际返回不足 K 时按实际长度计算（等价于超出部分 rel=0）</li>
 *   <li>聚合只统计成功 Case</li>
 * </ul>
 */
public final class EvalMetricsCalculator {

    public static final List<Integer> KS = List.of(1, 3, 5, 10);

    /** MRR 截断排名：与 Hit@10 / NDCG@10 保持同一观察窗口。 */
    public static final int MRR_K = 10;

    private EvalMetricsCalculator() {
    }

    /** 单 Case 文档级指标（全 K 保留在内存中用于聚合，落库只取部分字段）。 */
    public record CaseMetrics(
            Integer firstHitRank,
            Map<String, Boolean> hitAtK,
            Map<String, Double> recallAtK,
            Map<String, Double> precisionAtK,
            Map<String, Double> ndcgAtK,
            double mrr,
            List<Long> retrievedDocumentIds,
            List<Double> retrievedScores) {

        public double recallAt(int k) {
            return recallAtK.getOrDefault(String.valueOf(k), 0.0);
        }

        public double ndcgAt(int k) {
            return ndcgAtK.getOrDefault(String.valueOf(k), 0.0);
        }
    }

    /** 单 Case 切片级指标，仅当 Case 标注了 relevantChunkIds 时生成。 */
    public record ChunkCaseMetrics(
            Integer firstHitRank,
            Map<String, Boolean> hitAtK,
            Map<String, Double> recallAtK,
            Map<String, Double> precisionAtK,
            Map<String, Double> ndcgAtK,
            double mrr) {

        public double recallAt(int k) {
            return recallAtK.getOrDefault(String.valueOf(k), 0.0);
        }

        public double ndcgAt(int k) {
            return ndcgAtK.getOrDefault(String.valueOf(k), 0.0);
        }
    }

    private record LevelMetrics(
            Integer firstHitRank,
            Map<String, Boolean> hitAtK,
            Map<String, Double> recallAtK,
            Map<String, Double> precisionAtK,
            Map<String, Double> ndcgAtK,
            double mrr) {
    }

    /** 计算单条 Case 的文档级检索指标。 */
    public static CaseMetrics caseMetrics(RecallTestResponse response, List<Long> relevantDocumentIds) {
        List<RecallTestResponse.RecallResultItem> items = finalResults(response);
        Set<Long> relevant = relevantDocumentIds == null ? Set.of() : new LinkedHashSet<>(relevantDocumentIds);

        List<Long> docSequence = new ArrayList<>(items.size());
        List<Double> scores = new ArrayList<>(items.size());
        for (RecallTestResponse.RecallResultItem item : items) {
            docSequence.add(item.getDocumentId());
            scores.add(item.getScore());
        }

        LevelMetrics level = compute(docSequence, relevant);
        return new CaseMetrics(level.firstHitRank(), level.hitAtK(), level.recallAtK(),
                level.precisionAtK(), level.ndcgAtK(), level.mrr(), docSequence, scores);
    }

    /**
     * 计算单条 Case 的切片级指标。
     *
     * <p>仅当 Case 标注了证据切片时返回结果，否则返回 null，由调用方回退文档级。</p>
     */
    public static ChunkCaseMetrics chunkCaseMetrics(RecallTestResponse response, List<Long> relevantChunkIds) {
        if (relevantChunkIds == null || relevantChunkIds.isEmpty()) {
            return null;
        }
        List<RecallTestResponse.RecallResultItem> items = finalResults(response);
        List<Long> chunkSequence = new ArrayList<>(items.size());
        for (RecallTestResponse.RecallResultItem item : items) {
            chunkSequence.add(item.getChunkId());
        }
        LevelMetrics level = compute(chunkSequence, new LinkedHashSet<>(relevantChunkIds));
        return new ChunkCaseMetrics(level.firstHitRank(), level.hitAtK(), level.recallAtK(),
                level.precisionAtK(), level.ndcgAtK(), level.mrr());
    }

    /**
     * 计算单条 Case 的内容级指标（多标签 + 子串匹配）。
     *
     * <p>与切片级的区别：不再要求检索块 id 与标注块 id 完全相等，
     * 只要检索块包含 gold 块的文本片段（或命中自动扩展的重叠副本）即视为命中。</p>
     *
     * <p>Recall / NDCG 的分母只取标注块，不含自动并入的重叠副本：副本命中会映射回它的
     * 标注块，因此「召回标注块」与「召回副本」得分一致，不会因副本数量压低 Recall。</p>
     *
     * @param goldSet 内容级 gold 集（标注块 + 自动扩展的重叠副本，含副本归属关系）
     */
    public static ChunkCaseMetrics contentCaseMetrics(RecallTestResponse response,
                                                      EvalContentMatcher.GoldSet goldSet) {
        if (goldSet == null || goldSet.isEmpty()) {
            return null;
        }
        List<RecallTestResponse.RecallResultItem> items = finalResults(response);
        List<Long> sequence = EvalContentMatcher.contentSequence(items, goldSet);
        LevelMetrics level = compute(sequence, new LinkedHashSet<>(goldSet.annotatedIds()), true);
        return new ChunkCaseMetrics(level.firstHitRank(), level.hitAtK(), level.recallAtK(),
                level.precisionAtK(), level.ndcgAtK(), level.mrr());
    }

    private static List<RecallTestResponse.RecallResultItem> finalResults(RecallTestResponse response) {
        return response != null && response.getResults() != null && response.getResults().getFinalResults() != null
                ? response.getResults().getFinalResults()
                : List.of();
    }

    /**
     * 通用排名指标计算：文档级与切片级共用，只是 sequence 的元素含义不同。
     *
     * @param countPrecisionPerItem 内容级专用：Precision 按「检索结果条数」计数，
     *                              避免多个检索块映射到同一标注块时分母塌缩导致虚高；
     *                              文档/切片级按 ID 去重计数，避免同文档多切片重复刷分
     */
    private static LevelMetrics compute(List<Long> sequence, Set<Long> relevant) {
        return compute(sequence, relevant, false);
    }

    private static LevelMetrics compute(List<Long> sequence, Set<Long> relevant, boolean countPrecisionPerItem) {
        Integer firstHitRank = null;
        for (int i = 0; i < sequence.size(); i++) {
            Long id = sequence.get(i);
            if (id != null && relevant.contains(id)) {
                firstHitRank = i + 1;
                break;
            }
        }

        Map<String, Boolean> hitAtK = new HashMap<>();
        Map<String, Double> recallAtK = new HashMap<>();
        Map<String, Double> precisionAtK = new HashMap<>();
        Map<String, Double> ndcgAtK = new HashMap<>();
        for (int k : KS) {
            int limit = Math.min(k, sequence.size());
            Set<Long> uniqueRelevant = new LinkedHashSet<>();
            Set<Long> scoredIds = new LinkedHashSet<>();
            double dcg = 0.0;
            for (int i = 0; i < limit; i++) {
                Long id = sequence.get(i);
                if (id == null) {
                    continue;
                }
                if (!scoredIds.add(id)) {
                    continue;
                }
                if (relevant.contains(id)) {
                    uniqueRelevant.add(id);
                    dcg += 1.0 / log2(scoredIds.size() + 1.0);
                }
            }
            hitAtK.put(String.valueOf(k), !uniqueRelevant.isEmpty());
            recallAtK.put(String.valueOf(k), relevant.isEmpty() ? 0.0 : round4((double) uniqueRelevant.size() / relevant.size()));
            int precisionHits = countPrecisionPerItem
                    ? countRelevantItems(sequence, relevant, limit) : uniqueRelevant.size();
            precisionAtK.put(String.valueOf(k), round4((double) precisionHits / k));

            double idcg = 0.0;
            int idealLength = Math.min(relevant.size(), k);
            for (int i = 0; i < idealLength; i++) {
                idcg += 1.0 / log2(i + 2.0);
            }
            ndcgAtK.put(String.valueOf(k), idcg == 0.0 ? 0.0 : round4(dcg / idcg));
        }

        double mrr = firstHitRank == null || firstHitRank > MRR_K ? 0.0 : round4(1.0 / firstHitRank);
        return new LevelMetrics(firstHitRank, hitAtK, recallAtK, precisionAtK, ndcgAtK, mrr);
    }

    /** 按检索结果条数统计相关命中数（内容级专用，不去重）。 */
    private static int countRelevantItems(List<Long> sequence, Set<Long> relevant, int limit) {
        int hits = 0;
        for (int i = 0; i < limit; i++) {
            Long id = sequence.get(i);
            if (id != null && relevant.contains(id)) {
                hits++;
            }
        }
        return hits;
    }

    /**
     * 聚合成功 Case 的汇总指标。
     *
     * @param successful           成功 Case 的指标列表
     * @param totalMsList          成功 Case 的耗时（与 successful 等长）
     * @param rewriteEvaluatedCount 参与改写统计的 Case 数（含负样本，与检索指标分母不同）
     * @param rewriteEffectiveCount 实际发生有效改写的 Case 数
     * @param rewriteFallbackCount LLM 改写回退的 Case 数
     * @param pathDistribution     改写路径分布计数
     * @param failedCount          失败 Case 数
     */
    /** 兼容旧调用方：不统计改写链路时的便捷重载。 */
    public static EvalMetricsSummary aggregate(List<CaseMetrics> successful, List<Long> totalMsList,
                                               int failedCount) {
        return aggregate(successful, totalMsList, 0L, 0L, 0L, new HashMap<>(), failedCount);
    }

    public static EvalMetricsSummary aggregate(List<CaseMetrics> successful, List<Long> totalMsList,
                                               long rewriteEvaluatedCount,
                                               long rewriteEffectiveCount,
                                               long rewriteFallbackCount,
                                               Map<String, Integer> pathDistribution,
                                               int failedCount) {
        int n = successful.size();
        if (n == 0) {
            return null;
        }
        Map<String, Double> hitRate = new HashMap<>();
        Map<String, Double> recall = new HashMap<>();
        Map<String, Double> precision = new HashMap<>();
        Map<String, Double> ndcg = new HashMap<>();
        for (int k : KS) {
            String key = String.valueOf(k);
            double hit = 0, rec = 0, prec = 0;
            for (CaseMetrics m : successful) {
                hit += Boolean.TRUE.equals(m.hitAtK().get(key)) ? 1 : 0;
                rec += m.recallAtK().getOrDefault(key, 0.0);
                prec += m.precisionAtK().getOrDefault(key, 0.0);
            }
            hitRate.put(key, round4(hit / n));
            recall.put(key, round4(rec / n));
            precision.put(key, round4(prec / n));
        }
        double mrrSum = 0, ndcg5Sum = 0, ndcg10Sum = 0;
        for (CaseMetrics m : successful) {
            mrrSum += m.mrr();
            ndcg5Sum += m.ndcgAt(5);
            ndcg10Sum += m.ndcgAt(10);
        }
        ndcg.put("5", round4(ndcg5Sum / n));
        ndcg.put("10", round4(ndcg10Sum / n));

        List<Long> sorted = new ArrayList<>(totalMsList);
        sorted.sort(Long::compareTo);
        long total = 0;
        for (Long ms : sorted) {
            total += ms == null ? 0 : ms;
        }

        return EvalMetricsSummary.builder()
                .hitRate(hitRate)
                .recall(recall)
                .precision(precision)
                .mrr(round4(mrrSum / n))
                .ndcg(ndcg)
                .avgMs(Math.round((double) total / n))
                .p50Ms(percentile(sorted, 0.50))
                .p95Ms(percentile(sorted, 0.95))
                .rewriteEffectiveRate(rate(rewriteEffectiveCount, rewriteEvaluatedCount))
                .rewriteFallbackRate(rate(rewriteFallbackCount, rewriteEvaluatedCount))
                .rewritePathDistribution(distribution(pathDistribution, rewriteEvaluatedCount))
                .successCount(n)
                .failedCount(failedCount)
                .build();
    }

    /**
     * 在文档级汇总基础上补充切片级汇总。
     *
     * <p>文档级指标覆盖全部成功 Case；切片级指标只统计有证据切片标注的 Case，
     * 避免混合口径被平均后失真。</p>
     */
    public static EvalMetricsSummary aggregateWithChunk(
            List<CaseMetrics> successful,
            List<ChunkCaseMetrics> chunkSuccessful,
            List<ChunkCaseMetrics> contentSuccessful,
            List<Long> totalMsList,
            long rewriteEvaluatedCount,
            long rewriteEffectiveCount,
            long rewriteFallbackCount,
            Map<String, Integer> pathDistribution,
            int failedCount) {
        EvalMetricsSummary summary = aggregate(successful, totalMsList, rewriteEvaluatedCount,
                rewriteEffectiveCount, rewriteFallbackCount, pathDistribution, failedCount);
        if (summary == null) {
            return null;
        }
        int chunkCount = chunkSuccessful == null ? 0 : chunkSuccessful.size();
        summary.setChunkAnnotatedCount(chunkCount);
        summary.setDocumentLevelCount(Math.max(0, successful.size() - chunkCount));
        if (chunkCount > 0) {
            SubsetAggregate chunk = subsetAggregate(chunkSuccessful);
            summary.setChunkHitRate(chunk.hitRate());
            summary.setChunkRecall(chunk.recall());
            summary.setChunkPrecision(chunk.precision());
            summary.setChunkMrr(chunk.mrr());
            summary.setChunkNdcg(chunk.ndcg());
        }
        if (contentSuccessful != null && !contentSuccessful.isEmpty()) {
            SubsetAggregate content = subsetAggregate(contentSuccessful);
            summary.setContentHitRate(content.hitRate());
            summary.setContentRecall(content.recall());
            summary.setContentPrecision(content.precision());
            summary.setContentMrr(content.mrr());
            summary.setContentNdcg(content.ndcg());
        }
        return summary;
    }

    private record SubsetAggregate(Map<String, Double> hitRate, Map<String, Double> recall,
                                   Map<String, Double> precision, Double mrr,
                                   Map<String, Double> ndcg) {
    }

    /**
     * 按题型聚合文档级指标。
     *
     * <p>题型分项只复用单题型内部的宏观平均，不重复计算改写/耗时以外的全局指标；
     * 没有样本的题型不会出现在结果里。</p>
     */
    public static Map<String, EvalCaseTypeMetrics> byCaseType(
            Map<String, List<CaseMetrics>> metricsByType,
            Map<String, List<Long>> timesByType) {
        Map<String, EvalCaseTypeMetrics> result = new LinkedHashMap<>();
        if (metricsByType == null) {
            return result;
        }
        for (Map.Entry<String, List<CaseMetrics>> entry : metricsByType.entrySet()) {
            List<CaseMetrics> metrics = entry.getValue();
            if (metrics == null || metrics.isEmpty()) {
                continue;
            }
            List<Long> times = timesByType == null
                    ? List.of()
                    : timesByType.getOrDefault(entry.getKey(), List.of());
            EvalMetricsSummary summary = aggregate(metrics, times, 0);
            if (summary == null) {
                continue;
            }
            result.put(entry.getKey(), EvalCaseTypeMetrics.builder()
                    .caseCount(metrics.size())
                    .hitRate(summary.getHitRate())
                    .recall(summary.getRecall())
                    .mrr(summary.getMrr())
                    .ndcg(summary.getNdcg())
                    .avgMs(summary.getAvgMs())
                    .build());
        }
        return result;
    }

    /** 切片级 / 内容级共用的子集指标聚合。 */
    private static SubsetAggregate subsetAggregate(List<ChunkCaseMetrics> metrics) {
        int count = metrics.size();
        Map<String, Double> hitRate = new HashMap<>();
        Map<String, Double> recall = new HashMap<>();
        Map<String, Double> precision = new HashMap<>();
        Map<String, Double> ndcg = new HashMap<>();
        for (int k : KS) {
            String key = String.valueOf(k);
            double hit = 0, rec = 0, prec = 0;
            for (ChunkCaseMetrics m : metrics) {
                hit += Boolean.TRUE.equals(m.hitAtK().get(key)) ? 1 : 0;
                rec += m.recallAtK().getOrDefault(key, 0.0);
                prec += m.precisionAtK().getOrDefault(key, 0.0);
            }
            hitRate.put(key, round4(hit / count));
            recall.put(key, round4(rec / count));
            precision.put(key, round4(prec / count));
        }
        double mrrSum = 0;
        double ndcg5Sum = 0;
        double ndcg10Sum = 0;
        for (ChunkCaseMetrics m : metrics) {
            mrrSum += m.mrr();
            ndcg5Sum += m.ndcgAt(5);
            ndcg10Sum += m.ndcgAt(10);
        }
        ndcg.put("5", round4(ndcg5Sum / count));
        ndcg.put("10", round4(ndcg10Sum / count));
        return new SubsetAggregate(hitRate, recall, precision, round4(mrrSum / count), ndcg);
    }

    private static Map<String, Double> distribution(Map<String, Integer> counts, long total) {
        Map<String, Double> result = new HashMap<>();
        if (counts == null || total <= 0) {
            return result;
        }
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                result.put(entry.getKey(), round4((double) entry.getValue() / total));
            }
        }
        return result;
    }

    /** 比率型指标；分母为 0 时返回 null，避免出现 0/0 被误读成 0%。 */
    private static Double rate(long count, long total) {
        return total <= 0 ? null : round4((double) count / total);
    }

    /** nearest-rank 百分位：sorted[ceil(p*N)-1]。 */
    private static Long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return null;
        }
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        index = Math.max(0, Math.min(index, sorted.size() - 1));
        return sorted.get(index);
    }

    /** 阶段耗时维度，与检索链路保持一致。 */
    public static final List<String> STAGES = List.of("rewrite", "vector", "bm25", "rerank");

    public record StageLatency(Map<String, Long> avg, Map<String, Long> p50, Map<String, Long> p95) {
    }

    /**
     * 分阶段统计耗时：每个阶段各自计算平均 / P50 / P95，跳过无样本的阶段。
     *
     * <p>P50 是某阶段自身耗时的中位数，用于回答"时间花在哪个阶段"，不能把总耗时的
     * P50 归因到单个阶段。</p>
     */
    public static StageLatency stageLatency(Map<String, List<Long>> samples) {
        Map<String, Long> avg = new LinkedHashMap<>();
        Map<String, Long> p50 = new LinkedHashMap<>();
        Map<String, Long> p95 = new LinkedHashMap<>();
        for (String stage : STAGES) {
            List<Long> values = samples.get(stage);
            if (values == null || values.isEmpty()) {
                continue;
            }
            List<Long> sorted = new ArrayList<>(values);
            sorted.sort(Long::compareTo);
            long sum = 0;
            for (Long value : sorted) {
                sum += value;
            }
            avg.put(stage, Math.round((double) sum / sorted.size()));
            p50.put(stage, percentile(sorted, 0.50));
            p95.put(stage, percentile(sorted, 0.95));
        }
        return new StageLatency(avg, p50, p95);
    }

    private static double log2(double v) {
        return Math.log(v) / Math.log(2);
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
