package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalAblationVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.ModelConfig;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.ModelConfigMapper;
import com.hai.aiknowledgebase.mapper.TokenUsageLogMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.hai.aiknowledgebase.service.EvalMetricRegistry.Level;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 多 Run 消融对比：指标差值、相邻配置变化、噪声提示与 Case 级下钻。 */
@Service
@RequiredArgsConstructor
public class EvalAblationService {

    private static final int MIN_RUNS = 2;
    private static final int MAX_RUNS = 10;
    private static final int MAX_CASE_SAMPLES = 100;
    private static final double NOISE_THRESHOLD = 0.02;

    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalDatasetMapper datasetMapper;
    private final TokenUsageLogMapper tokenUsageLogMapper;
    private final ModelConfigMapper modelConfigMapper;
    private final KbPermissionService kbPermissionService;
    private final ParamValueProvider paramValueProvider;

    public EvalAblationVO compare(List<Long> runIds, Long baselineRunId) {
        List<Long> distinctIds = validateRunIds(runIds);
        Map<Long, EvalRun> byId = runMapper.selectBatchIds(distinctIds).stream()
                .collect(Collectors.toMap(EvalRun::getId, Function.identity()));
        if (byId.size() != distinctIds.size()) {
            throw new BusinessException(400, "部分评测运行不存在，请刷新后重试");
        }

        List<EvalRun> runs = distinctIds.stream().map(byId::get)
                .sorted(Comparator.comparing(EvalRun::getId)).toList();
        EvalRun first = runs.get(0);
        for (EvalRun run : runs) {
            if (!"SUCCESS".equals(run.getState()) || run.getMetricsSummary() == null) {
                throw new BusinessException(400, "仅成功运行可参与消融对比：Run " + run.getId());
            }
            if (!Objects.equals(first.getDatasetId(), run.getDatasetId())
                    || !Objects.equals(first.getKbId(), run.getKbId())) {
                throw new BusinessException(400, "消融对比仅支持同评测集、同知识库的运行");
            }
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), first.getKbId(), Role.VIEWER);

        Long baselineId = baselineRunId == null ? first.getId() : baselineRunId;
        EvalRun baseline = byId.get(baselineId);
        if (baseline == null) {
            throw new BusinessException(400, "基线运行必须包含在已选运行中");
        }
        EvalDataset dataset = datasetMapper.selectById(first.getDatasetId());
        int minSampleSize = paramValueProvider.getInt("eval.compare.minSampleSize", 30);
        Map<Long, String> rerankModels = resolveRerankModels(runs);

        List<EvalAblationVO.RunItem> items = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int reportSampleSize = runs.stream().mapToInt(this::sampleSize).min().orElse(0);
        if (reportSampleSize < minSampleSize) {
            warnings.add("有效样本最少仅 " + reportSampleSize + " 条，低于最小样本量 "
                    + minSampleSize + "，所有指标变化均需按可能的噪声解读");
        }
        List<EvalRun> rerankRuns = runs.stream()
                .filter(run -> rerankModels.containsKey(run.getId())).toList();
        if (rerankRuns.stream().map(run -> rerankModels.get(run.getId())).distinct().count() > 1) {
            String modelDetail = rerankRuns.stream()
                    .map(run -> "Run " + run.getId() + "=" + rerankModels.get(run.getId()))
                    .collect(Collectors.joining("，"));
            warnings.add("所选运行使用了不同 Rerank 模型（" + modelDetail
                    + "），跨这些 Run 的 Rerank 效果对比不干净，模型差异属于混淆变量");
        }
        for (EvalRun run : runs) {
            if (!Objects.equals(run.getTotalCases(), baseline.getTotalCases())
                    || !Objects.equals(run.getSuccessCount(), baseline.getSuccessCount())) {
                warnings.add("Run " + run.getId() + " 与基线的 Case 数或成功数不同，指标可比性下降");
            }
            int pairSampleSize = Math.min(sampleSize(run), sampleSize(baseline));
            items.add(EvalAblationVO.RunItem.builder()
                    .runId(run.getId())
                    .name(run.getName())
                    .createdAt(run.getCreatedAt())
                    .configSnapshot(run.getConfigSnapshot())
                    .rerankModel(rerankModels.get(run.getId()))
                    .sampleSize(sampleSize(run))
                    .metrics(buildMetrics(run.getMetricsSummary(), baseline.getMetricsSummary(),
                            pairSampleSize, minSampleSize))
                    .caseDiff(run.getId().equals(baselineId) ? null
                            : buildCaseDiff(run.getId(), baselineId, resolveLevel(
                                    run.getMetricsSummary(), baseline.getMetricsSummary())))
                    .build());
        }

        List<EvalAblationVO.Transition> transitions = new ArrayList<>();
        for (int i = 1; i < runs.size(); i++) {
            EvalRun from = runs.get(i - 1);
            EvalRun to = runs.get(i);
            EvalAblationVO.Transition transition = buildTransition(
                    from, to, rerankModels.get(from.getId()), rerankModels.get(to.getId()));
            transitions.add(transition);
            if (!Boolean.TRUE.equals(transition.getClean()) && !transition.getConfigChanges().isEmpty()) {
                warnings.add("Run " + from.getId() + " → Run " + to.getId() + "：" + transition.getAttribution());
            }
        }
        if (runs.stream().map(run -> EvalMetricRegistry.levelOf(run.getMetricsSummary())).distinct().count() > 1) {
            warnings.add("所选运行的默认可用口径不完全一致；报告并列展示切片级与内容级原始值，缺失指标不计算差值");
        }

        return EvalAblationVO.builder()
                .datasetId(first.getDatasetId())
                .datasetName(dataset == null ? null : dataset.getName())
                .baselineRunId(baselineId)
                .sampleSize(reportSampleSize)
                .minSampleSize(minSampleSize)
                .noiseThreshold(NOISE_THRESHOLD)
                .warnings(warnings)
                .runs(items)
                .transitions(transitions)
                .build();
    }

    private List<Long> validateRunIds(List<Long> runIds) {
        if (runIds == null) {
            throw new BusinessException(400, "请至少选择 2 个运行");
        }
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(runIds));
        distinctIds.removeIf(Objects::isNull);
        if (distinctIds.size() < MIN_RUNS || distinctIds.size() > MAX_RUNS) {
            throw new BusinessException(400, "消融对比需选择 " + MIN_RUNS + "~" + MAX_RUNS + " 个运行");
        }
        return distinctIds;
    }

    /** 优先按运行时间窗读取真实调用模型；本地模型无流水时回退到冻结的模型配置 ID。 */
    private Map<Long, String> resolveRerankModels(List<EvalRun> runs) {
        Map<Long, String> result = new LinkedHashMap<>();
        for (EvalRun run : runs) {
            if (run.getConfigSnapshot() == null || !Boolean.TRUE.equals(run.getConfigSnapshot().getEnableRerank())) {
                continue;
            }
            Set<String> actualModels = new LinkedHashSet<>();
            if (run.getStartedAt() != null && run.getFinishedAt() != null) {
                List<TokenUsageLog> logs = tokenUsageLogMapper.selectList(new LambdaQueryWrapper<TokenUsageLog>()
                        .select(TokenUsageLog::getId, TokenUsageLog::getModelName, TokenUsageLog::getCreateTime)
                        .eq(TokenUsageLog::getBizType, "RERANK")
                        .ge(TokenUsageLog::getCreateTime, run.getStartedAt().minusSeconds(1))
                        .le(TokenUsageLog::getCreateTime, run.getFinishedAt().plusSeconds(1))
                        .orderByAsc(TokenUsageLog::getCreateTime));
                logs.stream().map(TokenUsageLog::getModelName)
                        .filter(name -> name != null && !name.isBlank())
                        .forEach(actualModels::add);
            }
            if (!actualModels.isEmpty()) {
                result.put(run.getId(), String.join(" / ", actualModels));
                continue;
            }
            String configId = run.getParamSnapshot() == null ? null : run.getParamSnapshot().get("model.rerank.id");
            Long id = parseLong(configId);
            ModelConfig config = id == null ? null : modelConfigMapper.selectById(id);
            if (config != null && config.getModelName() != null && !config.getModelName().isBlank()) {
                result.put(run.getId(), config.getModelName());
            } else {
                result.put(run.getId(), configId == null ? "未记录" : "模型配置 #" + configId);
            }
        }
        return result;
    }

    private Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Map<String, EvalAblationVO.MetricValue> buildMetrics(
            EvalMetricsSummary current, EvalMetricsSummary baseline, int sampleSize, int minSampleSize) {
        Map<String, EvalAblationVO.MetricValue> metrics = new LinkedHashMap<>();
        putRatio(metrics, "chunkHitRate@1", mapValue(current.getChunkHitRate(), "1"),
                mapValue(baseline.getChunkHitRate(), "1"), sampleSize, minSampleSize);
        putRatio(metrics, "chunkHitRate@3", mapValue(current.getChunkHitRate(), "3"),
                mapValue(baseline.getChunkHitRate(), "3"), sampleSize, minSampleSize);
        putRatio(metrics, "chunkHitRate@5", mapValue(current.getChunkHitRate(), "5"),
                mapValue(baseline.getChunkHitRate(), "5"), sampleSize, minSampleSize);
        putRatio(metrics, "chunkMrr", current.getChunkMrr(), baseline.getChunkMrr(), sampleSize, minSampleSize);
        putRatio(metrics, "chunkNdcg@10", mapValue(current.getChunkNdcg(), "10"),
                mapValue(baseline.getChunkNdcg(), "10"), sampleSize, minSampleSize);
        putRatio(metrics, "contentHitRate@1", mapValue(current.getContentHitRate(), "1"),
                mapValue(baseline.getContentHitRate(), "1"), sampleSize, minSampleSize);
        putRatio(metrics, "contentHitRate@3", mapValue(current.getContentHitRate(), "3"),
                mapValue(baseline.getContentHitRate(), "3"), sampleSize, minSampleSize);
        putRatio(metrics, "contentHitRate@5", mapValue(current.getContentHitRate(), "5"),
                mapValue(baseline.getContentHitRate(), "5"), sampleSize, minSampleSize);
        putRatio(metrics, "contentMrr", current.getContentMrr(), baseline.getContentMrr(), sampleSize, minSampleSize);
        putRatio(metrics, "contentNdcg@10", mapValue(current.getContentNdcg(), "10"),
                mapValue(baseline.getContentNdcg(), "10"), sampleSize, minSampleSize);
        putMs(metrics, "avgMs", current.getAvgMs(), baseline.getAvgMs(), sampleSize < minSampleSize);
        putMs(metrics, "p50Ms", current.getP50Ms(), baseline.getP50Ms(), sampleSize < minSampleSize);
        putMs(metrics, "p95Ms", current.getP95Ms(), baseline.getP95Ms(), sampleSize < minSampleSize);
        return metrics;
    }

    private void putRatio(Map<String, EvalAblationVO.MetricValue> metrics, String key,
                          Double current, Double baseline, int sampleSize, int minSampleSize) {
        Double delta = current == null || baseline == null ? null : current - baseline;
        boolean noisy = delta != null && (sampleSize < minSampleSize || Math.abs(delta) < NOISE_THRESHOLD);
        metrics.put(key, metric(current, baseline, delta, "RATIO", noisy));
    }

    private void putMs(Map<String, EvalAblationVO.MetricValue> metrics, String key,
                       Long current, Long baseline, boolean noisy) {
        Double currentValue = current == null ? null : current.doubleValue();
        Double baselineValue = baseline == null ? null : baseline.doubleValue();
        Double delta = currentValue == null || baselineValue == null ? null : currentValue - baselineValue;
        metrics.put(key, metric(currentValue, baselineValue, delta, "MS", delta != null && noisy));
    }

    private EvalAblationVO.MetricValue metric(Double current, Double baseline, Double delta,
                                               String unit, boolean noisy) {
        return EvalAblationVO.MetricValue.builder()
                .current(current).baseline(baseline).delta(delta).unit(unit).noisy(noisy).build();
    }

    private EvalAblationVO.Transition buildTransition(EvalRun from, EvalRun to,
                                                       String fromModel, String toModel) {
        List<EvalAblationVO.ConfigChange> changes = configChanges(from, to, fromModel, toModel);
        Level level = resolveLevel(from.getMetricsSummary(), to.getMetricsSummary());
        Map<String, Double> fromMetrics = EvalMetricRegistry.extract(from.getMetricsSummary(),
                List.of("hitRate@1", "mrr", "ndcg@10", "avgMs", "p95Ms"), level);
        Map<String, Double> toMetrics = EvalMetricRegistry.extract(to.getMetricsSummary(),
                List.of("hitRate@1", "mrr", "ndcg@10", "avgMs", "p95Ms"), level);
        Map<String, Double> deltas = new LinkedHashMap<>();
        fromMetrics.forEach((key, value) -> {
            Double current = toMetrics.get(key);
            deltas.put(key, value == null || current == null ? null : current - value);
        });

        String description = transitionDescription(changes);
        boolean clean = changes.size() == 1;
        String attribution;
        if (changes.isEmpty()) {
            attribution = "配置完全一致，差异只能作为重复性波动，不作组件归因";
        } else if (clean) {
            attribution = "单变量对比，可将指标变化作为主要关联因素；仍需结合样本量判断";
        } else {
            attribution = "该组对比不干净：" + changes.stream().map(EvalAblationVO.ConfigChange::getLabel)
                    .collect(Collectors.joining("、")) + " 同时变化，不能单独归因";
        }
        return EvalAblationVO.Transition.builder()
                .fromRunId(from.getId()).toRunId(to.getId())
                .fromRunName(from.getName()).toRunName(to.getName())
                .metricLevel(level.name())
                .description(description)
                .clean(clean)
                .attribution(attribution)
                .configChanges(changes)
                .metricDeltas(deltas)
                .build();
    }

    /** 关闭 Rerank 时其参数不参与生效，避免把「开启 Rerank」误报成多变量变化。 */
    private List<EvalAblationVO.ConfigChange> configChanges(EvalRun from, EvalRun to,
                                                             String fromModel, String toModel) {
        EvalRunConfig a = from.getConfigSnapshot();
        EvalRunConfig b = to.getConfigSnapshot();
        List<EvalAblationVO.ConfigChange> changes = new ArrayList<>();
        if (a == null || b == null) {
            if (a != b) {
                changes.add(change("config", "配置快照", displayValue("config", a), displayValue("config", b)));
            }
            return changes;
        }
        addChange(changes, "strategy", "检索策略", a.getStrategy(), b.getStrategy());
        addChange(changes, "topK", "Top-K", a.getTopK(), b.getTopK());
        addChange(changes, "threshold", "向量阈值", a.getThreshold(), b.getThreshold());
        addChange(changes, "bm25Threshold", "BM25 相对阈值", a.getBm25Threshold(), b.getBm25Threshold());
        addChange(changes, "enableRerank", "Rerank", a.getEnableRerank(), b.getEnableRerank());
        addChange(changes, "enableRewrite", "查询改写", a.getEnableRewrite(), b.getEnableRewrite());
        addChange(changes, "excludeKeywords", "排除关键词", a.getExcludeKeywords(), b.getExcludeKeywords());
        if (Boolean.TRUE.equals(a.getEnableRerank()) && Boolean.TRUE.equals(b.getEnableRerank())) {
            addChange(changes, "rerankStage", "Rerank 阶段", a.getRerankStage(), b.getRerankStage());
            addChange(changes, "rerankThreshold", "Rerank 阈值", a.getRerankThreshold(), b.getRerankThreshold());
            addChange(changes, "rerankMaxDocs", "精排候选上限", a.getRerankMaxDocs(), b.getRerankMaxDocs());
            addChange(changes, "candidateMultiplier", "候选池倍数", a.getCandidateMultiplier(), b.getCandidateMultiplier());
            addChange(changes, "maxCandidates", "候选池上限", a.getMaxCandidates(), b.getMaxCandidates());
            addChange(changes, "topN", "最终返回数", a.getTopN(), b.getTopN());
            addChange(changes, "rerankModel", "Rerank 模型", fromModel, toModel);
        }
        if ("hybrid".equals(a.getStrategy()) && "hybrid".equals(b.getStrategy())) {
            addChange(changes, "rrfK", "RRF 平滑系数", a.getRrfK(), b.getRrfK());
        }
        return changes;
    }

    private void addChange(List<EvalAblationVO.ConfigChange> changes, String key, String label,
                           Object from, Object to) {
        if (!Objects.equals(from, to)) {
            changes.add(change(key, label, displayValue(key, from), displayValue(key, to)));
        }
    }

    private EvalAblationVO.ConfigChange change(String key, String label, String from, String to) {
        return EvalAblationVO.ConfigChange.builder()
                .key(key).label(label).fromValue(from).toValue(to).build();
    }

    private String transitionDescription(List<EvalAblationVO.ConfigChange> changes) {
        if (changes.isEmpty()) {
            return "配置一致（重复运行）";
        }
        if (changes.size() > 1) {
            return "同时变更 " + changes.size() + " 项配置";
        }
        EvalAblationVO.ConfigChange change = changes.get(0);
        if ("enableRerank".equals(change.getKey())) {
            return "开启".equals(change.getToValue()) ? "新增 Rerank" : "移除 Rerank";
        }
        return change.getLabel() + "：" + change.getFromValue() + " → " + change.getToValue();
    }

    private String displayValue(String key, Object value) {
        if (value == null) {
            return "-";
        }
        if (value instanceof Boolean bool) {
            if ("enableRerank".equals(key) || "enableRewrite".equals(key)) {
                return bool ? "开启" : "关闭";
            }
            return bool.toString();
        }
        if (value instanceof List<?> list) {
            return list.isEmpty() ? "-" : list.stream().map(String::valueOf).collect(Collectors.joining(","));
        }
        if ("strategy".equals(key)) {
            return switch (String.valueOf(value)) {
                case "vector" -> "向量";
                case "bm25" -> "BM25";
                case "hybrid" -> "混合";
                default -> String.valueOf(value);
            };
        }
        return String.valueOf(value);
    }

    private EvalAblationVO.CaseDiff buildCaseDiff(Long currentRunId, Long baselineRunId, Level level) {
        List<EvalRunCase> currentCases = caseRows(currentRunId);
        List<EvalRunCase> baselineCases = caseRows(baselineRunId);
        Map<Long, EvalRunCase> baselineByCase = new LinkedHashMap<>();
        baselineCases.forEach(item -> baselineByCase.putIfAbsent(item.getCaseId(), item));
        int improved = 0;
        int regressed = 0;
        int unchanged = 0;
        int added = 0;
        List<EvalAblationVO.CaseChange> improvedCases = new ArrayList<>();
        List<EvalAblationVO.CaseChange> regressedCases = new ArrayList<>();
        for (EvalRunCase current : currentCases) {
            EvalRunCase baseline = baselineByCase.remove(current.getCaseId());
            if (baseline == null) {
                added++;
                continue;
            }
            boolean currentHit = isHit(current, level);
            boolean baselineHit = isHit(baseline, level);
            EvalAblationVO.CaseChange change = EvalAblationVO.CaseChange.builder()
                    .caseId(current.getCaseId()).query(current.getQuery())
                    .baselineRank(hitRank(baseline, level)).currentRank(hitRank(current, level)).build();
            if (currentHit && !baselineHit) {
                improved++;
                improvedCases.add(change);
            } else if (!currentHit && baselineHit) {
                regressed++;
                regressedCases.add(change);
            } else {
                unchanged++;
            }
        }
        improvedCases.sort(Comparator.comparing(EvalAblationVO.CaseChange::getCurrentRank,
                Comparator.nullsLast(Integer::compareTo)));
        regressedCases.sort(Comparator.comparing(EvalAblationVO.CaseChange::getBaselineRank,
                Comparator.nullsLast(Integer::compareTo)));
        return EvalAblationVO.CaseDiff.builder()
                .metricLevel(level.name())
                .improved(improved).regressed(regressed).unchanged(unchanged)
                .added(added).missing(baselineByCase.size())
                .improvedCases(improvedCases.stream().limit(MAX_CASE_SAMPLES).toList())
                .regressedCases(regressedCases.stream().limit(MAX_CASE_SAMPLES).toList())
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

    private boolean isHit(EvalRunCase runCase, Level level) {
        return runCase.getErrorMessage() == null && hitRank(runCase, level) != null;
    }

    private Integer hitRank(EvalRunCase runCase, Level level) {
        if (level == Level.CONTENT) {
            return runCase.getContentHitAtK() != null
                    ? runCase.getContentFirstHitRank() : runCase.getFirstHitRank();
        }
        if (level == Level.CHUNK && "CHUNK".equals(runCase.getHitLevel())) {
            return runCase.getChunkFirstHitRank();
        }
        return runCase.getFirstHitRank();
    }

    private Level resolveLevel(EvalMetricsSummary current, EvalMetricsSummary baseline) {
        if (hasContent(current) && hasContent(baseline)) {
            return Level.CONTENT;
        }
        return chunkCount(current) > 0 && chunkCount(baseline) > 0 ? Level.CHUNK : Level.DOCUMENT;
    }

    private boolean hasContent(EvalMetricsSummary summary) {
        return summary != null && summary.getContentHitRate() != null && !summary.getContentHitRate().isEmpty();
    }

    private int chunkCount(EvalMetricsSummary summary) {
        return summary == null || summary.getChunkAnnotatedCount() == null ? 0 : summary.getChunkAnnotatedCount();
    }

    private int sampleSize(EvalRun run) {
        Level level = EvalMetricRegistry.levelOf(run.getMetricsSummary());
        if (level != Level.DOCUMENT) {
            return chunkCount(run.getMetricsSummary());
        }
        if (run.getSuccessCount() != null) {
            return run.getSuccessCount();
        }
        return run.getMetricsSummary().getSuccessCount() == null ? 0 : run.getMetricsSummary().getSuccessCount();
    }

    private Double mapValue(Map<String, Double> values, String key) {
        return values == null ? null : values.get(key);
    }
}
