package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalCaseDiffVO;
import com.hai.aiknowledgebase.dto.eval.EvalComparisonVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricDiffVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalPriorityVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.hai.aiknowledgebase.service.EvalMetricRegistry.BetterWhen;
import com.hai.aiknowledgebase.service.EvalMetricRegistry.Level;
import com.hai.aiknowledgebase.service.EvalMetricRegistry.MetricDef;
import com.hai.aiknowledgebase.service.EvalMetricRegistry.Unit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 当前运行与基线的只读对比计算。 */
@Service
@RequiredArgsConstructor
public class EvalComparisonService {

    private static final double RATIO_FLAT_EPS = 0.0001;
    private static final double MS_FLAT_EPS = 1.0;
    private static final int MAX_REGRESSED_SAMPLES = 20;

    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalBaselineMapper baselineMapper;
    private final KbPermissionService kbPermissionService;
    private final ParamValueProvider paramValueProvider;

    /** 对比当前运行与指定基线；baselineId 为空时使用评测集默认基线。 */
    public EvalComparisonVO compare(Long currentRunId, Long baselineId) {
        EvalRun current = requireSuccessfulRun(currentRunId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), current.getKbId(), Role.VIEWER);

        EvalBaseline baseline = resolveBaseline(current.getDatasetId(), baselineId);
        if (baseline == null) {
            return noBaseline(currentRunId, "NO_DEFAULT_BASELINE", "当前评测集尚未设置默认基线");
        }
        EvalRun baselineRun = runMapper.selectById(baseline.getRunId());
        if (baselineRun == null) {
            return noBaseline(currentRunId, "BASELINE_RUN_MISSING", "基线对应的运行已不存在");
        }
        if (!Objects.equals(current.getDatasetId(), baselineRun.getDatasetId())) {
            throw new BusinessException(400, "仅支持同评测集运行对比");
        }
        if (!"SUCCESS".equals(baselineRun.getState()) || baselineRun.getMetricsSummary() == null) {
            return noBaseline(currentRunId, "BASELINE_NOT_COMPARABLE", "基线运行未成功结束，无法对比");
        }

        Level level = resolveLevel(current.getMetricsSummary(), baselineRun.getMetricsSummary());
        Level diagnosticLevel = diagnosticLevel(level);
        int sampleSize = sampleSize(current, level);
        List<String> warnings = buildWarnings(current, baselineRun, baseline, level);
        List<EvalMetricDiffVO> metrics = buildMetricDiffs(
                current.getMetricsSummary(), baselineRun.getMetricsSummary(), level, sampleSize);
        // 主口径附带上层更严格的对照口径：内容级 → 切片级 → 文档级，
        // 用于区分「重叠副本命中」与「根本没召回到」
        List<EvalMetricDiffVO> diagnosticMetrics = buildDiagnosticMetrics(
                current.getMetricsSummary(), baselineRun.getMetricsSummary(), diagnosticLevel);
        // 阶段耗时对比：定位性能变化来自重排、向量召回还是关键词召回
        List<EvalMetricDiffVO> stageMetrics = buildStageMetrics(
                current.getMetricsSummary(), baselineRun.getMetricsSummary());
        VerdictResult verdict = buildVerdict(metrics, sampleSize);
        String confidence = confidence(sampleSize);
        List<EvalPriorityVO> priorities = buildPriorities(metrics, diagnosticMetrics, confidence, level);
        EvalCaseDiffVO caseDiff = buildCaseDiff(currentRunId, baselineRun.getId(), level);

        return EvalComparisonVO.builder()
                .currentRunId(currentRunId)
                .baselineId(baseline.getId())
                .baselineRunId(baselineRun.getId())
                .baselineName(baseline.getName())
                .comparable(true)
                .verdict(verdict.verdict())
                .verdictText(verdictText(verdict.verdict()))
                .score(round(verdict.score(), 4))
                .hasCriticalRegression(verdict.hasCriticalRegression())
                .sampleSize(sampleSize)
                .confidence(confidence)
                .metricLevel(level.name())
                .diagnosticLevel(diagnosticLevel == null ? null : diagnosticLevel.name())
                .chunkCoverage(round(coverage(current.getMetricsSummary()), 4))
                .chunkAnnotatedCount(chunkCount(current.getMetricsSummary()))
                .documentLevelCount(documentLevelCount(current.getMetricsSummary()))
                .warnings(warnings)
                .metrics(metrics)
                .documentMetrics(diagnosticMetrics)
                .stageMetrics(stageMetrics)
                .priorities(priorities)
                .caseDiff(caseDiff)
                .build();
    }

    /**
     * 判定本次对比采用的口径。
     *
     * <p>优先级：内容级 → 切片级 → 文档级。只有双方都有同口径数据才采用该口径，
     * 避免把不同口径的指标放在一起比较得出错误结论。</p>
     */
    private Level resolveLevel(EvalMetricsSummary current, EvalMetricsSummary baseline) {
        if (hasContent(current) && hasContent(baseline)) {
            return Level.CONTENT;
        }
        return chunkCount(current) > 0 && chunkCount(baseline) > 0 ? Level.CHUNK : Level.DOCUMENT;
    }

    /** 对照口径：主口径的上一层严格口径，文档级没有对照。 */
    private Level diagnosticLevel(Level level) {
        if (level == Level.CONTENT) {
            return Level.CHUNK;
        }
        return level == Level.CHUNK ? Level.DOCUMENT : null;
    }

    private boolean hasContent(EvalMetricsSummary summary) {
        return summary != null && summary.getContentHitRate() != null && !summary.getContentHitRate().isEmpty();
    }

    private int chunkCount(EvalMetricsSummary summary) {
        return summary == null || summary.getChunkAnnotatedCount() == null
                ? 0 : summary.getChunkAnnotatedCount();
    }

    private int documentLevelCount(EvalMetricsSummary summary) {
        return summary == null || summary.getDocumentLevelCount() == null
                ? 0 : summary.getDocumentLevelCount();
    }

    /** 切片标注覆盖率：已标注切片的成功 Case 占全部成功 Case 的比例。 */
    private double coverage(EvalMetricsSummary summary) {
        int total = chunkCount(summary) + documentLevelCount(summary);
        return total == 0 ? 0 : (double) chunkCount(summary) / total;
    }

    private EvalBaseline resolveBaseline(Long datasetId, Long baselineId) {
        if (baselineId != null) {
            EvalBaseline baseline = baselineMapper.selectById(baselineId);
            if (baseline == null) {
                throw new BusinessException(400, "基线不存在");
            }
            return baseline;
        }
        return baselineMapper.selectOne(new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getDatasetId, datasetId)
                .eq(EvalBaseline::getStatus, "ACTIVE")
                .eq(EvalBaseline::getIsDefault, true)
                .last("LIMIT 1"));
    }

    private EvalRun requireSuccessfulRun(Long runId) {
        EvalRun run = runId == null ? null : runMapper.selectById(runId);
        if (run == null) {
            throw new BusinessException(400, "评测运行不存在");
        }
        if (!"SUCCESS".equals(run.getState()) || run.getMetricsSummary() == null) {
            throw new BusinessException(400, "仅成功运行可参与对比");
        }
        return run;
    }

    private EvalComparisonVO noBaseline(Long currentRunId, String reason, String warning) {
        return EvalComparisonVO.builder()
                .currentRunId(currentRunId)
                .comparable(false)
                .reason(reason)
                .verdict("UNKNOWN")
                .verdictText("暂无可对比基线")
                .score(0D)
                .hasCriticalRegression(false)
                .metricLevel(Level.DOCUMENT.name())
                .chunkCoverage(0D)
                .warnings(List.of(warning))
                .metrics(List.of())
                .priorities(List.of())
                .build();
    }

    private List<String> buildWarnings(EvalRun current, EvalRun baselineRun, EvalBaseline baseline,
                                       Level level) {
        List<String> warnings = new ArrayList<>();
        if ("ARCHIVED".equals(baseline.getStatus())) {
            warnings.add("当前基线已归档，仅用于历史对比");
        }
        if (!Objects.equals(current.getTotalCases(), baselineRun.getTotalCases())) {
            warnings.add("评测集 Case 数已变化（基线 " + baselineRun.getTotalCases()
                    + " / 当前 " + current.getTotalCases() + "），指标可比性下降");
        }

        int currentChunkCount = chunkCount(current.getMetricsSummary());
        int baselineChunkCount = chunkCount(baselineRun.getMetricsSummary());
        boolean currentHasContent = hasContent(current.getMetricsSummary());
        boolean baselineHasContent = hasContent(baselineRun.getMetricsSummary());
        if (currentHasContent != baselineHasContent) {
            warnings.add("内容级数据仅" + (currentHasContent ? "当前运行" : "基线运行")
                    + "存在，本次退回" + (level == Level.CHUNK ? "切片级" : "文档级")
                    + "口径，内容级指标不参与比较");
        }
        if (level != Level.DOCUMENT) {
            double minCoverage = paramValueProvider.getDouble("eval.compare.chunk.minCoverage", 0.8);
            double currentCoverage = coverage(current.getMetricsSummary());
            double baselineCoverage = coverage(baselineRun.getMetricsSummary());
            if (currentCoverage < minCoverage) {
                warnings.add("当前运行切片标注覆盖率 " + formatPercent(currentCoverage)
                        + "，低于建议值 " + formatPercent(minCoverage)
                        + "，精细口径结论代表性有限（仅 " + currentChunkCount + " 条 Case 有证据切片标注）");
            }
            if (baselineCoverage < minCoverage) {
                warnings.add("基线运行切片标注覆盖率 " + formatPercent(baselineCoverage)
                        + "，" + (level == Level.CONTENT ? "内容级" : "切片级")
                        + "指标只统计已标注 Case，与当前运行存在样本差异");
            }
        } else if (currentChunkCount > 0 || baselineChunkCount > 0) {
            warnings.add("两侧口径不一致（当前 " + currentChunkCount + " / 基线 " + baselineChunkCount
                    + " 条 Case 带切片标注），本次已退回文档级口径，命中判定偏宽松");
        }

        int minSample = paramValueProvider.getInt("eval.compare.minSampleSize", 30);
        int sample = sampleSize(current, level);
        if (sample < minSample) {
            warnings.add("本次有效样本仅 " + sample + " 条，低于最小样本量 " + minSample + "，变化可能为噪声");
        }
        String configDiff = configDiff(current.getConfigSnapshot(), baselineRun.getConfigSnapshot());
        if (!configDiff.isBlank()) {
            warnings.add("本次与基线存在配置差异：" + configDiff);
        }
        return warnings;
    }

    private String configDiff(EvalRunConfig current, EvalRunConfig baseline) {
        if (current == null || baseline == null) {
            return "";
        }
        List<String> diffs = new ArrayList<>();
        addDiff(diffs, "strategy", current.getStrategy(), baseline.getStrategy());
        addDiff(diffs, "topK", current.getTopK(), baseline.getTopK());
        addDiff(diffs, "threshold", current.getThreshold(), baseline.getThreshold());
        addDiff(diffs, "bm25Threshold", current.getBm25Threshold(), baseline.getBm25Threshold());
        addDiff(diffs, "rrfK", current.getRrfK(), baseline.getRrfK());
        addDiff(diffs, "enableRerank", current.getEnableRerank(), baseline.getEnableRerank());
        addDiff(diffs, "rerankStage", current.getRerankStage(), baseline.getRerankStage());
        addDiff(diffs, "rerankThreshold", current.getRerankThreshold(), baseline.getRerankThreshold());
        addDiff(diffs, "rerankMaxDocs", current.getRerankMaxDocs(), baseline.getRerankMaxDocs());
        addDiff(diffs, "candidateMultiplier", current.getCandidateMultiplier(), baseline.getCandidateMultiplier());
        addDiff(diffs, "maxCandidates", current.getMaxCandidates(), baseline.getMaxCandidates());
        addDiff(diffs, "topN", current.getTopN(), baseline.getTopN());
        addDiff(diffs, "enableRewrite", current.getEnableRewrite(), baseline.getEnableRewrite());
        return String.join("、", diffs);
    }

    private void addDiff(List<String> diffs, String name, Object current, Object baseline) {
        if (!Objects.equals(current, baseline)) {
            diffs.add(name + "（当前 " + current + " / 基线 " + baseline + "）");
        }
    }

    private List<EvalMetricDiffVO> buildMetricDiffs(EvalMetricsSummary current, EvalMetricsSummary baseline,
                                                    Level level, int sampleSize) {
        List<EvalMetricDiffVO> diffs = new ArrayList<>();
        for (MetricDef def : EvalMetricRegistry.metrics()) {
            EvalMetricDiffVO diff = toDiff(def, current, baseline, level, true, sampleSize);
            if (diff != null) {
                diffs.add(diff);
            }
        }
        return diffs;
    }

    /**
     * 阶段耗时对比：分别对比改写 / 向量召回 / 关键词召回 / 重排的平均耗时。
     *
     * <p>只做平均耗时，用于回答"变慢/变快发生在哪个阶段"；未启用的阶段不展示。</p>
     */
    private List<EvalMetricDiffVO> buildStageMetrics(EvalMetricsSummary current, EvalMetricsSummary baseline) {
        if (current == null || current.getStageAvgMs() == null || current.getStageAvgMs().isEmpty()) {
            return List.of();
        }
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("rewrite", "改写耗时");
        labels.put("vector", "向量召回耗时");
        labels.put("bm25", "关键词召回耗时");
        labels.put("rerank", "重排耗时");
        Map<String, Long> baselineStage = baseline == null ? Map.of() : baseline.getStageAvgMs();
        List<EvalMetricDiffVO> diffs = new ArrayList<>();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            Long currentValue = current.getStageAvgMs().get(entry.getKey());
            Long baselineValue = baselineStage == null ? null : baselineStage.get(entry.getKey());
            if (currentValue == null && baselineValue == null) {
                continue;
            }
            Double diff = currentValue == null || baselineValue == null
                    ? null : (double) (currentValue - baselineValue);
            Double changeRate = diff == null || baselineValue == null || baselineValue == 0
                    ? null : diff / baselineValue;
            diffs.add(EvalMetricDiffVO.builder()
                    .key("stageAvg." + entry.getKey())
                    .label(entry.getValue())
                    .current(currentValue == null ? null : currentValue.doubleValue())
                    .baseline(baselineValue == null ? null : baselineValue.doubleValue())
                    .diff(diff)
                    .changeRate(changeRate)
                    .direction(diff == null || Math.abs(diff) < 1e-9 ? "FLAT" : (diff > 0 ? "UP" : "DOWN"))
                    .betterWhen("LOWER")
                    .unit("MS")
                    .level(Level.DOCUMENT.name())
                    .anomaly(false)
                    .build());
        }
        return diffs;
    }

    /** 主口径的对照指标：与主表同口径指标一一对应，只展示不参与结论。 */
    private List<EvalMetricDiffVO> buildDiagnosticMetrics(EvalMetricsSummary current, EvalMetricsSummary baseline,
                                                          Level diagnosticLevel) {
        if (diagnosticLevel == null) {
            return List.of();
        }
        List<EvalMetricDiffVO> diffs = new ArrayList<>();
        for (MetricDef def : EvalMetricRegistry.metrics()) {
            if (!def.supportsChunk()) {
                continue;
            }
            EvalMetricDiffVO diff = toDiff(def, current, baseline, diagnosticLevel, false, 0);
            if (diff != null) {
                diffs.add(diff);
            }
        }
        return diffs;
    }

    /**
     * 生成单指标差异；两侧取值都为 null 时返回 null 表示跳过该指标。
     *
     * @param scored 是否参与结论计算，false 表示仅供对照，不做异常判定
     */
    private EvalMetricDiffVO toDiff(MetricDef def, EvalMetricsSummary current, EvalMetricsSummary baseline,
                                    Level level, boolean scored, int sampleSize) {
        Double currentValue = def.extractorFor(level).apply(current);
        Double baselineValue = def.extractorFor(level).apply(baseline);
        if (currentValue == null && baselineValue == null) {
            return null;
        }
        Double diff = currentValue == null || baselineValue == null ? null : currentValue - baselineValue;
        Double changeRate = diff == null || baselineValue == null || baselineValue == 0
                ? null : diff / baselineValue;
        String direction = direction(def, diff);
        return EvalMetricDiffVO.builder()
                .key(def.key())
                .label(def.label())
                .current(currentValue)
                .baseline(baselineValue)
                .diff(diff)
                .changeRate(changeRate)
                .direction(direction)
                .betterWhen(def.betterWhen().name())
                .unit(def.unit().name())
                .level(level.name())
                .anomaly(scored && isAnomaly(def, diff, changeRate, level, sampleSize))
                .build();
    }

    private VerdictResult buildVerdict(List<EvalMetricDiffVO> metrics, int sampleSize) {
        double score = 0;
        boolean hasWeighted = false;
        boolean hasCriticalRegression = false;
        for (EvalMetricDiffVO metric : metrics) {
            MetricDef def = EvalMetricRegistry.require(metric.getKey());
            if (def.weight() <= 0 || metric.getCurrent() == null || metric.getBaseline() == null) {
                continue;
            }
            hasWeighted = true;
            score += normalized(def, metric) * def.weight();
            if (Boolean.TRUE.equals(metric.getAnomaly())
                    && !"UNKNOWN".equals(metric.getDirection())
                    && !isBetter(def, metric.getDirection())) {
                hasCriticalRegression = true;
            }
        }
        // 持平带至少覆盖「一条 Case 翻转」带来的分数变化，避免小样本下单条 Case 抖动就翻转结论
        double configured = paramValueProvider.getDouble("eval.compare.stableScore", 0.01);
        double caseResolution = sampleSize > 0 ? maxWeightedRatioWeight() / sampleSize : 0;
        double stable = Math.max(configured, caseResolution);
        String verdict;
        if (!hasWeighted) {
            verdict = "UNKNOWN";
        } else if (score > stable) {
            verdict = "IMPROVED";
        } else if (score < -stable) {
            verdict = "DEGRADED";
        } else {
            verdict = "STABLE";
        }
        return new VerdictResult(verdict, score, hasCriticalRegression);
    }

    private List<EvalPriorityVO> buildPriorities(List<EvalMetricDiffVO> metrics,
                                                 List<EvalMetricDiffVO> diagnosticMetrics,
                                                 String confidence, Level level) {
        double confidenceFactor = switch (confidence) {
            case "HIGH" -> 1.0;
            case "MEDIUM" -> 0.8;
            default -> 0.5;
        };
        Map<String, String> diagnosticDirection = new LinkedHashMap<>();
        for (EvalMetricDiffVO diagnosticMetric : diagnosticMetrics) {
            diagnosticDirection.put(diagnosticMetric.getKey(), diagnosticMetric.getDirection());
        }
        List<PriorityCandidate> candidates = new ArrayList<>();
        for (EvalMetricDiffVO metric : metrics) {
            MetricDef def = EvalMetricRegistry.require(metric.getKey());
            if (def.weight() <= 0 || metric.getDiff() == null
                    || "FLAT".equals(metric.getDirection()) || "UNKNOWN".equals(metric.getDirection())) {
                continue;
            }
            if (isBetter(def, metric.getDirection())) {
                continue;
            }
            double priorityScore = Math.abs(normalized(def, metric)) * def.weight() * confidenceFactor;
            candidates.add(new PriorityCandidate(metric, def, priorityScore));
        }
        candidates.sort(Comparator.comparingDouble(PriorityCandidate::score).reversed());
        List<EvalPriorityVO> priorities = new ArrayList<>();
        String[] labels = {"P0", "P1", "P2"};
        for (int i = 0; i < Math.min(candidates.size(), labels.length); i++) {
            PriorityCandidate candidate = candidates.get(i);
            priorities.add(EvalPriorityVO.builder()
                    .priority(labels[i])
                    .metric(candidate.metric().getKey())
                    .label(candidate.metric().getLabel())
                    .reason(reason(candidate.def(), candidate.metric(), level,
                            diagnosticDirection.get(candidate.metric().getKey())))
                    .action(actionFor(candidate.metric().getKey()))
                    .build());
        }
        return priorities;
    }

    private EvalCaseDiffVO buildCaseDiff(Long currentRunId, Long baselineRunId, Level level) {
        List<EvalRunCase> currentCases = caseRows(currentRunId);
        List<EvalRunCase> baselineCases = caseRows(baselineRunId);
        Map<Long, EvalRunCase> baselineByCase = new LinkedHashMap<>();
        for (EvalRunCase baselineCase : baselineCases) {
            baselineByCase.putIfAbsent(baselineCase.getCaseId(), baselineCase);
        }

        int improved = 0;
        int regressed = 0;
        int unchanged = 0;
        int added = 0;
        List<EvalCaseDiffVO.RegressedCase> samples = new ArrayList<>();
        for (EvalRunCase currentCase : currentCases) {
            EvalRunCase baselineCase = baselineByCase.remove(currentCase.getCaseId());
            if (baselineCase == null) {
                added++;
                continue;
            }
            boolean currentHit = isHit(currentCase, level);
            boolean baselineHit = isHit(baselineCase, level);
            if (currentHit && !baselineHit) {
                improved++;
            } else if (!currentHit && baselineHit) {
                regressed++;
                if (samples.size() < MAX_REGRESSED_SAMPLES) {
                    samples.add(EvalCaseDiffVO.RegressedCase.builder()
                            .caseId(currentCase.getCaseId())
                            .query(currentCase.getQuery())
                            .baselineRank(hitRank(baselineCase, level))
                            .currentRank(hitRank(currentCase, level))
                            .build());
                }
            } else {
                unchanged++;
            }
        }
        samples.sort(Comparator.comparing(EvalCaseDiffVO.RegressedCase::getBaselineRank,
                Comparator.nullsLast(Integer::compareTo)));
        return EvalCaseDiffVO.builder()
                .improved(improved)
                .regressed(regressed)
                .unchanged(unchanged)
                .added(added)
                .missing(baselineByCase.size())
                .regressedCases(samples)
                .build();
    }

    private List<EvalRunCase> caseRows(Long runId) {
        return runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .select(EvalRunCase::getCaseId, EvalRunCase::getQuery,
                        EvalRunCase::getFirstHitRank, EvalRunCase::getHitLevel,
                        EvalRunCase::getChunkFirstHitRank,
                        EvalRunCase::getContentFirstHitRank, EvalRunCase::getContentHitAtK,
                        EvalRunCase::getErrorMessage)
                .eq(EvalRunCase::getRunId, runId));
    }

    /**
     * 判断单条 Case 是否命中。
     *
     * <p>切片级口径下优先按 Case 自身的 hitLevel 判定；历史 Case 没有该字段时回退文档级，
     * 避免口径升级后旧数据被全部判为未命中。</p>
     */
    private boolean isHit(EvalRunCase runCase, Level level) {
        return runCase.getErrorMessage() == null && hitRank(runCase, level) != null;
    }

    private Integer hitRank(EvalRunCase runCase, Level level) {
        if (level == Level.CONTENT) {
            // 有内容级数据时以内容级排名为准（null 表示真实未命中）；
            // 无内容级数据的 Case（未标注切片）回退文档级，避免被误判为回归
            return runCase.getContentHitAtK() != null
                    ? runCase.getContentFirstHitRank()
                    : runCase.getFirstHitRank();
        }
        if (level == Level.CHUNK && "CHUNK".equals(runCase.getHitLevel())) {
            return runCase.getChunkFirstHitRank();
        }
        return runCase.getFirstHitRank();
    }

    private String direction(MetricDef def, Double diff) {
        if (diff == null) {
            return "UNKNOWN";
        }
        double epsilon = def.unit() == Unit.MS ? MS_FLAT_EPS : RATIO_FLAT_EPS;
        if (Math.abs(diff) < epsilon) {
            return "FLAT";
        }
        return diff > 0 ? "UP" : "DOWN";
    }

    private boolean isAnomaly(MetricDef def, Double diff, Double changeRate, Level level, int sampleSize) {
        String thresholdKey = def.thresholdKeyFor(level);
        if (thresholdKey == null || diff == null) {
            return false;
        }
        double threshold = paramValueProvider.getDouble(thresholdKey, def.thresholdDefaultFor(level));
        if (def.unit() == Unit.MS) {
            return changeRate != null && Math.abs(changeRate) >= threshold;
        }
        // 比率型：阈值不低于「一条 Case 的粒度」，避免小样本下单条 Case 抖动触发异常
        double resolution = sampleSize > 0 ? 1.0 / sampleSize : 0;
        return Math.abs(diff) >= Math.max(threshold, resolution);
    }

    /** 有权重的比率型指标最大权重，用于换算「一条 Case 翻转」对应的总分变化。 */
    private double maxWeightedRatioWeight() {
        return EvalMetricRegistry.metrics().stream()
                .filter(def -> def.weight() > 0 && def.unit() == Unit.RATIO)
                .mapToDouble(MetricDef::weight)
                .max()
                .orElse(0);
    }

    private boolean isBetter(MetricDef def, String direction) {
        if (def.betterWhen() == BetterWhen.NEUTRAL) {
            return true;
        }
        return def.betterWhen() == BetterWhen.HIGHER ? "UP".equals(direction) : "DOWN".equals(direction);
    }

    private double normalized(MetricDef def, EvalMetricDiffVO metric) {
        if (def.unit() == Unit.MS) {
            if (metric.getBaseline() == null || metric.getBaseline() == 0) {
                return 0;
            }
            return clamp(-(metric.getCurrent() - metric.getBaseline()) / metric.getBaseline());
        }
        return clamp(metric.getCurrent() - metric.getBaseline());
    }

    private double clamp(double value) {
        return Math.max(-1, Math.min(1, value));
    }

    /**
     * 参与比较的有效样本量。
     *
     * <p>切片级口径只统计带证据切片标注的成功 Case，若沿用成功 Case 总数会把置信度算虚高。</p>
     */
    private int sampleSize(EvalRun run, Level level) {
        EvalMetricsSummary summary = run.getMetricsSummary();
        if (level == Level.CHUNK || level == Level.CONTENT) {
            return chunkCount(summary);
        }
        // 文档级只统计正样本：负样本不参与检索指标，计入分母会虚增置信度
        if (summary != null) {
            int positives = (summary.getChunkAnnotatedCount() == null ? 0 : summary.getChunkAnnotatedCount())
                    + (summary.getDocumentLevelCount() == null ? 0 : summary.getDocumentLevelCount());
            if (positives > 0) {
                return positives;
            }
        }
        if (run.getSuccessCount() != null) {
            return run.getSuccessCount();
        }
        return summary == null || summary.getSuccessCount() == null
                ? 0 : summary.getSuccessCount();
    }

    private String confidence(int sampleSize) {
        if (sampleSize >= 50) {
            return "HIGH";
        }
        return sampleSize >= 20 ? "MEDIUM" : "LOW";
    }

    private String verdictText(String verdict) {
        return switch (verdict) {
            case "IMPROVED" -> "整体提升";
            case "DEGRADED" -> "整体下降";
            case "STABLE" -> "整体持平";
            default -> "暂无可比指标";
        };
    }

    private String reason(MetricDef def, EvalMetricDiffVO metric, Level level, String diagnosticDirection) {
        String reason;
        if (def.unit() == Unit.MS) {
            reason = "上升 " + formatPercent(metric.getChangeRate());
        } else {
            reason = "下降 " + formatPercentagePoint(metric.getDiff()) + " 个百分点";
        }
        if (Boolean.TRUE.equals(metric.getAnomaly())) {
            reason += "，超过异常阈值";
        }
        boolean metricDown = "DOWN".equals(metric.getDirection());
        boolean diagnosticNotDown = diagnosticDirection != null && !"DOWN".equals(diagnosticDirection);
        // 切片级下降而文档级未同步下降，说明文档能召回但证据段落没排上来
        if (level == Level.CHUNK && diagnosticNotDown && metricDown) {
            reason += "；文档级同期未下降，优先排查精排参数与切片粒度";
        }
        // 内容级下降而切片级未同步下降，说明命中主要来自重叠副本，需关注切分重叠策略
        if (level == Level.CONTENT && diagnosticNotDown && metricDown) {
            reason += "；切片级同期未下降，说明命中依赖重叠副本，优先排查切片重叠与切分粒度";
        }
        return reason;
    }

    private String actionFor(String key) {
        if (key.startsWith("hitRate")) {
            return "检查 retrieval.topK、retrieval.vectorMinScore、retrieval.rrfK 与 rerank.candidateCount";
        }
        if (key.startsWith("recall")) {
            return "检查 retrieval.vectorMinScore、retrieval.hybridEnabled 与 rerank.maxDocs";
        }
        if (key.startsWith("precision")) {
            return "检查 rerank.minScore 与 rerank.candidateCount";
        }
        if ("mrr".equals(key)) {
            return "检查 rerank.enabled、rerank.minScore 与 rerank.candidateCount";
        }
        if (key.startsWith("ndcg")) {
            return "检查 rerank 精排参数与 topN 配置";
        }
        if ("p95Ms".equals(key)) {
            return "检查 rerank.timeoutMs、queryRewrite.llmTimeoutMs 与 rerank.candidateCount";
        }
        if (key.endsWith("Ms")) {
            return "检查 rerank.candidateCount、rerank.docMaxChars 与 queryRewrite.llmTimeoutMs";
        }
        if ("rewriteFallbackRate".equals(key)) {
            return "检查 queryRewrite.llm.enabled、queryRewrite.llmTimeoutMs 与云端模型配置";
        }
        if ("rewriteEffectiveRate".equals(key)) {
            return "检查 queryRewrite.fidelityMinScore 与 queryRewrite.maxSubQueries";
        }
        return "结合配置快照与 Case 明细定位变化原因";
    }

    private String formatPercent(Double value) {
        return value == null ? "N/A" : String.format("%.2f%%", value * 100);
    }

    private String formatPercentagePoint(Double value) {
        return value == null ? "N/A" : String.format("%.2f", value * 100);
    }

    private Double round(double value, int scale) {
        double factor = Math.pow(10, scale);
        return Math.round(value * factor) / factor;
    }

    private record VerdictResult(String verdict, double score, boolean hasCriticalRegression) {
    }

    private record PriorityCandidate(EvalMetricDiffVO metric, MetricDef def, double score) {
    }
}
