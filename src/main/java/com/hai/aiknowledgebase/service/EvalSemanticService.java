package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalSemanticResultVO;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.EvalRunSemanticCase;
import com.hai.aiknowledgebase.entity.EvalSemanticTask;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunSemanticCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalSemanticTaskMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 评测语义评分服务（RAGAS 侧车）。
 *
 * <p>定位：独立观察指标，不参与加权总分与回归门禁。
 * 结果与基线对比前校验判官版本、提示词指纹与 ragas 版本，
 * 任一不一致即判为不可比，避免把判官换代误读为质量变化。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalSemanticService {

    private static final Map<String, String> METRIC_LABELS = new LinkedHashMap<>();

    static {
        METRIC_LABELS.put("faithfulness", "忠实度");
        METRIC_LABELS.put("answer_relevancy", "答案相关性");
        METRIC_LABELS.put("factual_correctness", "事实正确性(覆盖)");
        METRIC_LABELS.put("context_precision", "上下文精度");
        METRIC_LABELS.put("context_recall", "上下文召回");
    }

    private final EvalSemanticTaskMapper taskMapper;
    private final EvalRunSemanticCaseMapper scoreMapper;
    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalBaselineService baselineService;
    private final EvalSemanticExecutor executor;
    private final EvalSemanticClient client;
    private final ParamValueProvider paramValueProvider;
    private final KbPermissionService kbPermissionService;

    /** 触发语义评分：前置校验后返回 taskId，前端轮询进度。 */
    public Map<String, Object> start(Long runId) {
        EvalRun run = requireRun(runId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), run.getKbId(), Role.VIEWER);
        if (!enabled(run.getKbId())) {
            throw new BusinessException(400, "语义评分未开启，请先在参数管理中开启 eval.semantic.enabled");
        }
        if (!"SUCCESS".equals(run.getState())) {
            throw new BusinessException(400, "仅成功的评测运行可以执行语义评分");
        }

        List<EvalRunCase> pool = executor.eligibleCases(runId);
        if (pool.isEmpty()) {
            throw new BusinessException(400,
                    "本运行没有可用于评分的 Case：未生成任何模型答案，请确认运行配置已开启「答案生成」后重新运行");
        }
        long scorable = pool.stream().filter(EvalSemanticExecutor::hasReference).count();
        if (scorable == 0) {
            throw new BusinessException(400,
                    "没有可评分的 Case：请先为 Case 填写标准答案，语义评分依赖参考答案");
        }
        if (scorable > EvalSemanticExecutor.MAX_TOTAL_CASES) {
            throw new BusinessException(400, "单次最多评分 " + EvalSemanticExecutor.MAX_TOTAL_CASES
                    + " 条 Case（当前 " + scorable + " 条有标准答案），请缩减评测集后重试");
        }

        String endpoint = paramValueProvider.getString("eval.semantic.endpoint", run.getKbId(),
                "http://127.0.0.1:8100");
        if (!client.ping(endpoint)) {
            throw new BusinessException(400, "语义评分服务不可用，请先启动 eval-semantic 并检查判官配置");
        }

        EvalSemanticTask task = EvalSemanticTask.builder()
                .runId(runId)
                .datasetId(run.getDatasetId())
                .kbId(run.getKbId())
                .state("PENDING")
                .totalCases(pool.size())
                .processedCases(0)
                .scoredCases(0)
                .skippedCases(0)
                .failedCases(0)
                .createdBy(SecurityUtils.getCurrentUserId())
                .createdAt(LocalDateTime.now())
                .build();
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(400, "该运行已有语义评分任务进行中，请等待完成或取消后重试");
        }
        try {
            executor.submit(task.getId());
        } catch (TaskRejectedException e) {
            taskMapper.update(null, new LambdaUpdateWrapper<EvalSemanticTask>()
                    .eq(EvalSemanticTask::getId, task.getId())
                    .set(EvalSemanticTask::getState, "FAILED")
                    .set(EvalSemanticTask::getErrorMessage, "任务提交被拒绝")
                    .set(EvalSemanticTask::getFinishedAt, LocalDateTime.now()));
            throw new BusinessException(500, "语义评分任务提交失败，请稍后重试");
        }
        log.info("已提交语义评分任务: taskId={}, runId={}, totalCases={}, scorable={}",
                task.getId(), runId, pool.size(), scorable);
        return Map.of("taskId", task.getId());
    }

    /** 查询该运行最近一次语义评分任务与结果；无任务时 state=NONE。 */
    public EvalSemanticResultVO result(Long runId) {
        EvalRun run = requireRun(runId);
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), run.getKbId(), Role.VIEWER);
        boolean enabled = enabled(run.getKbId());
        EvalSemanticTask task = latestTask(runId);
        if (task == null) {
            return EvalSemanticResultVO.builder()
                    .enabled(enabled)
                    .state("NONE")
                    .metrics(List.of())
                    .cases(List.of())
                    .baselineMetrics(List.of())
                    .build();
        }

        List<EvalSemanticResultVO.MetricAvg> metrics = aggregate(task.getId());
        boolean terminal = !"PENDING".equals(task.getState()) && !"RUNNING".equals(task.getState());
        EvalSemanticResultVO.EvalSemanticResultVOBuilder builder = EvalSemanticResultVO.builder()
                .enabled(enabled)
                .taskId(task.getId())
                .state(task.getState())
                .totalCases(task.getTotalCases())
                .processedCases(task.getProcessedCases())
                .scoredCases(task.getScoredCases())
                .skippedCases(task.getSkippedCases())
                .failedCases(task.getFailedCases())
                .missingReferenceCases(terminal ? missingReferenceCount(runId) : null)
                .coverage(coverage(task))
                .judgeModel(task.getJudgeModel())
                .judgeVersion(task.getJudgeVersion())
                .promptHash(task.getPromptHash())
                .promptFingerprint(task.getPromptFingerprint())
                .fingerprintVersion(task.getFingerprintVersion())
                .judgePromptVersions(task.getJudgePromptVersions())
                .ragasVersion(task.getRagasVersion())
                .errorMessage(task.getErrorMessage())
                .metrics(metrics)
                .cases(caseScores(task.getId(), runId))
                .baselineMetrics(List.of())
                .createdAt(task.getCreatedAt())
                .finishedAt(task.getFinishedAt());

        if ("SUCCESS".equals(task.getState()) && !metrics.isEmpty()) {
            applyBaseline(builder, run, task, metrics);
        }
        return builder.build();
    }

    /** 取消语义评分：已落库的分数保留。 */
    public void cancel(Long taskId) {
        EvalSemanticTask task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(400, "语义评分任务不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), task.getKbId(), Role.VIEWER);
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<EvalSemanticTask>()
                .eq(EvalSemanticTask::getId, taskId)
                .in(EvalSemanticTask::getState, "PENDING", "RUNNING")
                .set(EvalSemanticTask::getState, "CANCELED")
                .set(EvalSemanticTask::getFinishedAt, LocalDateTime.now()));
        if (updated == 0) {
            throw new BusinessException(400, "任务已结束，无法取消");
        }
        executor.requestCancel(taskId);
    }

    private void applyBaseline(EvalSemanticResultVO.EvalSemanticResultVOBuilder builder,
                               EvalRun run, EvalSemanticTask task,
                               List<EvalSemanticResultVO.MetricAvg> current) {
        EvalBaseline baseline = baselineService.findDefault(run.getDatasetId());
        if (baseline == null) {
            builder.compareHint("未设置默认基线，暂无可比数据").comparable(null);
            return;
        }
        EvalSemanticTask baselineTask = latestSuccessTask(baseline.getRunId());
        if (baselineTask == null) {
            builder.compareHint("基线运行尚未执行语义评分").comparable(null);
            return;
        }
        String mismatch = judgeMismatch(task, baselineTask);
        if (mismatch != null) {
            builder.comparable(false).compareHint(mismatch);
            return;
        }
        Map<String, Double> baselineAvg = new LinkedHashMap<>();
        for (EvalSemanticResultVO.MetricAvg item : aggregate(baselineTask.getId())) {
            baselineAvg.put(item.getKey(), item.getAvg());
        }
        List<EvalSemanticResultVO.MetricDiff> diffs = new ArrayList<>();
        for (EvalSemanticResultVO.MetricAvg item : current) {
            Double base = baselineAvg.get(item.getKey());
            if (base == null || item.getAvg() == null) {
                continue;
            }
            diffs.add(EvalSemanticResultVO.MetricDiff.builder()
                    .key(item.getKey())
                    .label(item.getLabel())
                    .current(item.getAvg())
                    .baseline(base)
                    .diff(round4(item.getAvg() - base))
                    .build());
        }
        builder.comparable(true)
                .compareHint(baseline.getName())
                .baselineMetrics(diffs);
    }

    /**
     * 判官口径差异说明：返回 null 表示可比。
     *
     * <p>优先报「版本级」差异（ragas / 判官模型），再报提示词指纹差异，
     * 避免所有差异都归结为一句模糊的「不可比」。旧任务没有 64 位指纹时
     * 直接判为不可比，防止把提示词变更误读成检索质量变化。</p>
     */
    private String judgeMismatch(EvalSemanticTask task, EvalSemanticTask baseline) {
        if (task.getPromptFingerprint() == null || baseline.getPromptFingerprint() == null) {
            return "历史任务缺少判官提示词指纹（旧口径），请重新执行语义评分后再对比";
        }
        if (!Objects.equals(task.getFingerprintVersion(), baseline.getFingerprintVersion())) {
            return "指纹口径版本不同（" + nullSafe(baseline.getFingerprintVersion())
                    + " → " + nullSafe(task.getFingerprintVersion()) + "），请重新执行语义评分后再对比";
        }
        if (!Objects.equals(task.getRagasVersion(), baseline.getRagasVersion())) {
            return "RAGAS 版本与基线不一致（" + nullSafe(baseline.getRagasVersion())
                    + " → " + nullSafe(task.getRagasVersion()) + "），分数不可比";
        }
        if (!Objects.equals(task.getJudgeVersion(), baseline.getJudgeVersion())) {
            return "判官模型与基线不一致（" + nullSafe(baseline.getJudgeVersion())
                    + " → " + nullSafe(task.getJudgeVersion()) + "），分数不可比";
        }
        if (!Objects.equals(task.getPromptFingerprint(), baseline.getPromptFingerprint())) {
            return "判官提示词指纹与基线不一致（提示词或指标口径有变更），分数不可比";
        }
        return null;
    }

    private String nullSafe(String value) {
        return value == null || value.isBlank() ? "空" : value;
    }

    private List<EvalSemanticResultVO.MetricAvg> aggregate(Long taskId) {
        List<EvalRunSemanticCase> rows = scoreMapper.selectList(new LambdaQueryWrapper<EvalRunSemanticCase>()
                .eq(EvalRunSemanticCase::getTaskId, taskId));
        Map<String, List<Double>> grouped = new LinkedHashMap<>();
        for (EvalRunSemanticCase row : rows) {
            if (row.getScore() == null || !METRIC_LABELS.containsKey(row.getMetric())) {
                continue;
            }
            grouped.computeIfAbsent(row.getMetric(), ignored -> new ArrayList<>()).add(row.getScore());
        }
        List<EvalSemanticResultVO.MetricAvg> metrics = new ArrayList<>();
        for (Map.Entry<String, String> entry : METRIC_LABELS.entrySet()) {
            List<Double> values = grouped.get(entry.getKey());
            if (values == null || values.isEmpty()) {
                continue;
            }
            double sum = 0;
            for (Double value : values) {
                sum += value;
            }
            metrics.add(EvalSemanticResultVO.MetricAvg.builder()
                    .key(entry.getKey())
                    .label(entry.getValue())
                    .avg(round4(sum / values.size()))
                    .count(values.size())
                    .build());
        }
        return metrics;
    }

    /**
     * 逐 Case 明细：把长表（Case × 指标）转成一行一个 Case，附带问题原文与失败原因。
     *
     * <p>用于在运行详情页定位「是哪条 Case 拉低了均值」，避免只看平均数误判整体质量。</p>
     */
    private List<EvalSemanticResultVO.CaseScore> caseScores(Long taskId, Long runId) {
        List<EvalRunSemanticCase> rows = scoreMapper.selectList(new LambdaQueryWrapper<EvalRunSemanticCase>()
                .eq(EvalRunSemanticCase::getTaskId, taskId)
                .orderByAsc(EvalRunSemanticCase::getId));
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Map<String, Double>> scoresByCase = new LinkedHashMap<>();
        Map<Long, String> errorByCase = new LinkedHashMap<>();
        for (EvalRunSemanticCase row : rows) {
            if ("error".equals(row.getMetric())) {
                errorByCase.put(row.getCaseId(), row.getDetail());
                continue;
            }
            if (row.getScore() == null || !METRIC_LABELS.containsKey(row.getMetric())) {
                continue;
            }
            scoresByCase.computeIfAbsent(row.getCaseId(), ignored -> new LinkedHashMap<>())
                    .put(row.getMetric(), round4(row.getScore()));
        }
        Map<Long, String> queryByCase = new LinkedHashMap<>();
        for (EvalRunCase runCase : runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, runId))) {
            queryByCase.put(runCase.getCaseId(), runCase.getQuery());
        }
        List<Long> caseIds = new ArrayList<>(scoresByCase.keySet());
        for (Long caseId : errorByCase.keySet()) {
            if (!caseIds.contains(caseId)) {
                caseIds.add(caseId);
            }
        }
        caseIds.sort(null);
        List<EvalSemanticResultVO.CaseScore> cases = new ArrayList<>();
        for (Long caseId : caseIds) {
            cases.add(EvalSemanticResultVO.CaseScore.builder()
                    .caseId(caseId)
                    .query(queryByCase.get(caseId))
                    .scores(scoresByCase.getOrDefault(caseId, new LinkedHashMap<>()))
                    .error(errorByCase.get(caseId))
                    .build());
        }
        return cases;
    }

    /**
     * 无标准答案而被排除的 Case 数：正样本、未拒答、执行成功但没有参考答案。
     *
     * <p>这类 Case 没有模型答案（答案生成依赖标准答案），既不进入语义评分，
     * 也不能按 0 分计入均值；在汇总里单列数量，避免把「没评」误读成「答得差」。</p>
     */
    private int missingReferenceCount(Long runId) {
        List<EvalRunCase> cases = runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, runId)
                .isNull(EvalRunCase::getErrorMessage));
        int count = 0;
        for (EvalRunCase evalCase : cases) {
            if (EvalDatasetService.isNegativeCase(evalCase.getTags())
                    || Boolean.TRUE.equals(evalCase.getRefused())) {
                continue;
            }
            if (!EvalSemanticExecutor.hasReference(evalCase)) {
                count++;
            }
        }
        return count;
    }

    private Double coverage(EvalSemanticTask task) {        if (task.getTotalCases() == null || task.getTotalCases() == 0 || task.getScoredCases() == null) {
            return null;
        }
        return round4((double) task.getScoredCases() / task.getTotalCases());
    }

    private EvalSemanticTask latestTask(Long runId) {
        List<EvalSemanticTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<EvalSemanticTask>()
                .eq(EvalSemanticTask::getRunId, runId)
                .orderByDesc(EvalSemanticTask::getId)
                .last("LIMIT 1"));
        return tasks.isEmpty() ? null : tasks.get(0);
    }

    private EvalSemanticTask latestSuccessTask(Long runId) {
        if (runId == null) {
            return null;
        }
        List<EvalSemanticTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<EvalSemanticTask>()
                .eq(EvalSemanticTask::getRunId, runId)
                .eq(EvalSemanticTask::getState, "SUCCESS")
                .orderByDesc(EvalSemanticTask::getId)
                .last("LIMIT 1"));
        return tasks.isEmpty() ? null : tasks.get(0);
    }

    private EvalRun requireRun(Long runId) {
        EvalRun run = runId == null ? null : runMapper.selectById(runId);
        if (run == null) {
            throw new BusinessException(400, "评测运行不存在");
        }
        return run;
    }

    private boolean enabled(Long kbId) {
        return paramValueProvider.getBoolean("eval.semantic.enabled", kbId, false);
    }

    private double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
