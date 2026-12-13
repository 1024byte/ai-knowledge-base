package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 评测指标定义与提取的唯一来源。
 *
 * <p>对比与趋势统一从 {@link EvalMetricsSummary} 提取指标，避免两处各自硬编码指标名。</p>
 *
 * <p>同一逻辑指标同时定义文档级与切片级两套取值器：文档级只要召回到相关文档的任意切片即算命中，
 * 切片级要求证据切片本身出现在结果中，口径更严格。带 {@code chunkExtractor} 的指标才支持切片级，
 * 耗时与改写类指标与口径无关，永远使用文档级取值器。</p>
 */
public final class EvalMetricRegistry {

    public enum Unit {
        RATIO, MS
    }

    public enum BetterWhen {
        HIGHER, LOWER, NEUTRAL
    }

    /**
     * 指标口径。
     *
     * <ul>
     *   <li>DOCUMENT：文档级，召回到相关文档任意切片即命中</li>
     *   <li>CHUNK：切片级，要求标注证据切片精确出现在结果中</li>
     *   <li>CONTENT：内容级（文本级），允许命中携带同样文本的重叠副本切片</li>
     * </ul>
     */
    public enum Level {
        DOCUMENT, CHUNK, CONTENT
    }

    /**
     * @param weight                 整体结论权重，0 表示只展示不参与得分
     * @param thresholdKey           文档级口径下的异常阈值键，null 表示不参与异常判定
     * @param thresholdDefault       文档级阈值兜底值
     * @param chunkThresholdKey      切片级口径下的异常阈值键，null 表示沿用文档级
     * @param chunkThresholdDefault  切片级阈值兜底值
     * @param extractor              文档级取值器
     * @param chunkExtractor         切片级取值器，null 表示该指标与口径无关
     * @param contentExtractor       内容级取值器，null 表示该指标与口径无关
     */
    public record MetricDef(
            String key,
            String label,
            Unit unit,
            BetterWhen betterWhen,
            double weight,
            String thresholdKey,
            double thresholdDefault,
            String chunkThresholdKey,
            double chunkThresholdDefault,
            Function<EvalMetricsSummary, Double> extractor,
            Function<EvalMetricsSummary, Double> chunkExtractor,
            Function<EvalMetricsSummary, Double> contentExtractor
    ) {

        /** 仅提供文档级/切片级两套取值器的指标（耗时、改写类）。 */
        public MetricDef(String key, String label, Unit unit, BetterWhen betterWhen, double weight,
                         String thresholdKey, double thresholdDefault,
                         String chunkThresholdKey, double chunkThresholdDefault,
                         Function<EvalMetricsSummary, Double> extractor,
                         Function<EvalMetricsSummary, Double> chunkExtractor) {
            this(key, label, unit, betterWhen, weight, thresholdKey, thresholdDefault,
                    chunkThresholdKey, chunkThresholdDefault, extractor, chunkExtractor, null);
        }

        /** 是否支持切片级口径。 */
        public boolean supportsChunk() {
            return chunkExtractor != null;
        }

        /** 是否支持内容级口径。 */
        public boolean supportsContent() {
            return contentExtractor != null;
        }

        /** 按口径取用对应的取值器；该口径缺取值器时退回文档级。 */
        public Function<EvalMetricsSummary, Double> extractorFor(Level level) {
            if (level == Level.CONTENT && contentExtractor != null) {
                return contentExtractor;
            }
            if (level == Level.CHUNK && chunkExtractor != null) {
                return chunkExtractor;
            }
            return extractor;
        }

        /** 内容级与切片级同属精确到片段的严格口径，共用一套异常阈值。 */
        public String thresholdKeyFor(Level level) {
            return level != Level.DOCUMENT && chunkThresholdKey != null ? chunkThresholdKey : thresholdKey;
        }

        public double thresholdDefaultFor(Level level) {
            return level != Level.DOCUMENT && chunkThresholdKey != null ? chunkThresholdDefault : thresholdDefault;
        }
    }

    /**
     * 切片级阈值默认比文档级更宽：切片级要求精确到段落，波动天生更大，
     * 沿用文档级阈值会让异常告警大量误报。
     */
    private static final List<MetricDef> METRICS = List.of(
            new MetricDef("hitRate@1", "Hit Rate@1", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.hitRate", 0.02,
                    "eval.compare.threshold.chunk.hitRate", 0.03,
                    s -> mapValue(s.getHitRate(), "1"), s -> mapValue(s.getChunkHitRate(), "1"),
                    s -> mapValue(s.getContentHitRate(), "1")),
            new MetricDef("hitRate@3", "Hit Rate@3", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.hitRate", 0.02,
                    "eval.compare.threshold.chunk.hitRate", 0.03,
                    s -> mapValue(s.getHitRate(), "3"), s -> mapValue(s.getChunkHitRate(), "3"),
                    s -> mapValue(s.getContentHitRate(), "3")),
            new MetricDef("hitRate@5", "Hit Rate@5", Unit.RATIO, BetterWhen.HIGHER, 0.35,
                    "eval.compare.threshold.hitRate", 0.02,
                    "eval.compare.threshold.chunk.hitRate", 0.03,
                    s -> mapValue(s.getHitRate(), "5"), s -> mapValue(s.getChunkHitRate(), "5"),
                    s -> mapValue(s.getContentHitRate(), "5")),
            new MetricDef("hitRate@10", "Hit Rate@10", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.hitRate", 0.02,
                    "eval.compare.threshold.chunk.hitRate", 0.03,
                    s -> mapValue(s.getHitRate(), "10"), s -> mapValue(s.getChunkHitRate(), "10"),
                    s -> mapValue(s.getContentHitRate(), "10")),
            new MetricDef("recall@5", "Recall@5", Unit.RATIO, BetterWhen.HIGHER, 0.10,
                    "eval.compare.threshold.recall", 0.02,
                    "eval.compare.threshold.chunk.recall", 0.03,
                    s -> mapValue(s.getRecall(), "5"), s -> mapValue(s.getChunkRecall(), "5"),
                    s -> mapValue(s.getContentRecall(), "5")),
            new MetricDef("recall@10", "Recall@10", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.recall", 0.02,
                    "eval.compare.threshold.chunk.recall", 0.03,
                    s -> mapValue(s.getRecall(), "10"), s -> mapValue(s.getChunkRecall(), "10"),
                    s -> mapValue(s.getContentRecall(), "10")),
            new MetricDef("precision@5", "Precision@5", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.precision", 0.02,
                    "eval.compare.threshold.chunk.precision", 0.03,
                    s -> mapValue(s.getPrecision(), "5"), s -> mapValue(s.getChunkPrecision(), "5"),
                    s -> mapValue(s.getContentPrecision(), "5")),
            new MetricDef("precision@10", "Precision@10", Unit.RATIO, BetterWhen.HIGHER, 0,
                    "eval.compare.threshold.precision", 0.02,
                    "eval.compare.threshold.chunk.precision", 0.03,
                    s -> mapValue(s.getPrecision(), "10"), s -> mapValue(s.getChunkPrecision(), "10"),
                    s -> mapValue(s.getContentPrecision(), "10")),
            new MetricDef("mrr", "MRR", Unit.RATIO, BetterWhen.HIGHER, 0.20,
                    "eval.compare.threshold.mrr", 0.02,
                    "eval.compare.threshold.chunk.mrr", 0.03,
                    EvalMetricsSummary::getMrr, EvalMetricsSummary::getChunkMrr,
                    EvalMetricsSummary::getContentMrr),
            new MetricDef("ndcg@10", "NDCG@10", Unit.RATIO, BetterWhen.HIGHER, 0.20,
                    "eval.compare.threshold.ndcg", 0.02,
                    "eval.compare.threshold.chunk.ndcg", 0.03,
                    s -> mapValue(s.getNdcg(), "10"), s -> mapValue(s.getChunkNdcg(), "10"),
                    s -> mapValue(s.getContentNdcg(), "10")),
            new MetricDef("avgMs", "平均耗时", Unit.MS, BetterWhen.LOWER, 0.05,
                    "eval.compare.threshold.latencyRate", 0.10,
                    null, 0,
                    s -> longValue(s.getAvgMs()), null),
            new MetricDef("p50Ms", "P50 耗时", Unit.MS, BetterWhen.LOWER, 0,
                    "eval.compare.threshold.latencyRate", 0.10,
                    null, 0,
                    s -> longValue(s.getP50Ms()), null),
            new MetricDef("p95Ms", "P95 耗时", Unit.MS, BetterWhen.LOWER, 0.10,
                    "eval.compare.threshold.latencyRate", 0.10,
                    null, 0,
                    s -> longValue(s.getP95Ms()), null),
            new MetricDef("rewriteAppliedRate", "改写执行率", Unit.RATIO, BetterWhen.NEUTRAL, 0,
                    null, 0,
                    null, 0,
                    EvalMetricsSummary::getRewriteAppliedRate, null),
            new MetricDef("rewriteEffectiveRate", "改写有效率", Unit.RATIO, BetterWhen.HIGHER, 0,
                    null, 0,
                    null, 0,
                    EvalMetricsSummary::getRewriteEffectiveRate, null),
            new MetricDef("rewriteFallbackRate", "改写回退率", Unit.RATIO, BetterWhen.LOWER, 0,
                    null, 0,
                    null, 0,
                    EvalMetricsSummary::getRewriteFallbackRate, null)
    );

    private EvalMetricRegistry() {
    }

    public static List<MetricDef> metrics() {
        return METRICS;
    }

    public static Set<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        METRICS.forEach(metric -> keys.add(metric.key()));
        return keys;
    }

    public static MetricDef require(String key) {
        return METRICS.stream()
                .filter(metric -> metric.key().equals(key))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的指标键: " + key));
    }

    /** 依据汇总指标自身判断可用的口径：内容级 → 切片级 → 文档级。 */
    public static Level levelOf(EvalMetricsSummary summary) {
        if (summary == null) {
            return Level.DOCUMENT;
        }
        if (summary.getContentHitRate() != null && !summary.getContentHitRate().isEmpty()) {
            return Level.CONTENT;
        }
        if (summary.getChunkAnnotatedCount() != null && summary.getChunkAnnotatedCount() > 0) {
            return Level.CHUNK;
        }
        return Level.DOCUMENT;
    }

    /** 按指定指标键从汇总指标中提取值，口径由汇总指标自身决定，缺失时保留 null。 */
    public static Map<String, Double> extract(EvalMetricsSummary summary, List<String> keys) {
        return extract(summary, keys, levelOf(summary));
    }

    /** 按指定口径与指标键提取指标值，缺失时保留 null。 */
    public static Map<String, Double> extract(EvalMetricsSummary summary, List<String> keys, Level level) {
        Map<String, Double> values = new LinkedHashMap<>();
        if (summary == null) {
            return values;
        }
        for (String key : keys) {
            values.put(key, require(key).extractorFor(level).apply(summary));
        }
        return values;
    }

    private static Double mapValue(Map<String, Double> map, String key) {
        return map == null ? null : map.get(key);
    }

    private static Double longValue(Long value) {
        return value == null ? null : value.doubleValue();
    }
}
