package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalSemanticScoreRequest;
import com.hai.aiknowledgebase.dto.eval.EvalSemanticScoreResponse;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.EvalRunSemanticCase;
import com.hai.aiknowledgebase.entity.EvalSemanticTask;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunSemanticCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalSemanticTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 后台执行语义评分任务（RAGAS 侧车）。
 *
 * <p>与评测运行、Case 生成线程池隔离：语义评分耗时取决于判官模型，
 * 不能让它挤占检索评测队列。任务按批推进，每批落库并更新进度。</p>
 */
@Slf4j
@Service
public class EvalSemanticExecutor {

    public static final List<String> METRICS = List.of(
            "faithfulness", "answer_relevancy", "factual_correctness",
            "context_precision", "context_recall");

    /** 单任务最多评分的 Case 数：控制判官调用成本 */
    public static final int MAX_TOTAL_CASES = 120;

    private final EvalSemanticTaskMapper taskMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalRunSemanticCaseMapper scoreMapper;
    private final EvalSemanticClient client;
    private final ParamValueProvider paramValueProvider;
    private final PromptValueProvider promptValueProvider;
    private final PromptService promptService;
    private final ThreadPoolTaskExecutor executor;

    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    public EvalSemanticExecutor(EvalSemanticTaskMapper taskMapper,
                                EvalRunCaseMapper runCaseMapper,
                                EvalRunSemanticCaseMapper scoreMapper,
                                EvalSemanticClient client,
                                ParamValueProvider paramValueProvider,
                                PromptValueProvider promptValueProvider,
                                PromptService promptService,
                                @Qualifier("evalSemanticTaskExecutor") ThreadPoolTaskExecutor executor) {
        this.taskMapper = taskMapper;
        this.runCaseMapper = runCaseMapper;
        this.scoreMapper = scoreMapper;
        this.client = client;
        this.paramValueProvider = paramValueProvider;
        this.promptValueProvider = promptValueProvider;
        this.promptService = promptService;
        this.executor = executor;
    }

    public void submit(Long taskId) {
        executor.execute(() -> execute(taskId));
    }

    public void requestCancel(Long taskId) {
        cancelFlags.computeIfAbsent(taskId, ignored -> new AtomicBoolean()).set(true);
    }

    /** 可进入语义评分统计的 Case：非拒答且有模型答案。 */
    public static boolean eligible(EvalRunCase evalCase) {
        return !Boolean.TRUE.equals(evalCase.getRefused())
                && evalCase.getGeneratedAnswer() != null && !evalCase.getGeneratedAnswer().isBlank();
    }

    /** 实际可评分的 Case：在 eligible 基础上还要求有标准答案。 */
    public static boolean hasReference(EvalRunCase evalCase) {
        return evalCase.getReferenceAnswer() != null && !evalCase.getReferenceAnswer().isBlank();
    }

    /** 加载一个运行下全部可评分的 Case（按评测集顺序）。 */
    public List<EvalRunCase> eligibleCases(Long runId) {
        List<EvalRunCase> cases = runCaseMapper.selectList(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, runId)
                .isNull(EvalRunCase::getErrorMessage)
                .orderByAsc(EvalRunCase::getSortOrder)
                .orderByAsc(EvalRunCase::getId));
        return cases.stream().filter(EvalSemanticExecutor::eligible).toList();
    }

    private void execute(Long taskId) {
        EvalSemanticTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return;
        }
        int started = taskMapper.update(null, new LambdaUpdateWrapper<EvalSemanticTask>()
                .eq(EvalSemanticTask::getId, taskId)
                .eq(EvalSemanticTask::getState, "PENDING")
                .set(EvalSemanticTask::getState, "RUNNING")
                .set(EvalSemanticTask::getStartedAt, LocalDateTime.now()));
        if (started == 0) {
            return;
        }

        Long kbId = task.getKbId();
        String endpoint = paramValueProvider.getString("eval.semantic.endpoint", kbId,
                "http://127.0.0.1:8100");
        int topN = clamp(paramValueProvider.getInt("eval.semantic.topN", kbId, 5), 1, 10);
        int maxChars = clamp(paramValueProvider.getInt("eval.semantic.maxChars", kbId, 800), 200, 4000);
        int batchSize = clamp(paramValueProvider.getInt("eval.semantic.batchSize", kbId, 5), 1, 20);
        int timeoutMs = clamp(paramValueProvider.getInt("eval.semantic.timeoutMs", kbId, 180000), 10000, 600000);

        List<EvalRunCase> pool = eligibleCases(task.getRunId());
        // 缺标准答案的 Case 计入 skipped，覆盖率分母保持为全部可评正样本
        List<EvalRunCase> cases = pool.stream().filter(EvalSemanticExecutor::hasReference).toList();
        int missingReference = pool.size() - cases.size();
        // 重试幂等：清空该任务旧结果
        scoreMapper.delete(new LambdaQueryWrapper<EvalRunSemanticCase>()
                .eq(EvalRunSemanticCase::getTaskId, taskId));

        int processed = missingReference;
        int scored = 0;
        int failed = 0;
        int skipped = missingReference;
        String lastError = null;
        String judgeModel = task.getJudgeModel();
        String judgeVersion = task.getJudgeVersion();
        String promptHash = task.getPromptHash();
        String promptFingerprint = task.getPromptFingerprint();
        String fingerprintVersion = task.getFingerprintVersion();
        String ragasVersion = task.getRagasVersion();
        // 覆写层在执行开始时取一次：同一任务内不允许中途换口径，否则指纹与实际评分不一致
        Map<String, String> judgePromptVersions = new LinkedHashMap<>();
        Map<String, String> judgePrompts = loadJudgePrompts(judgePromptVersions);
        persistJudgePromptVersions(taskId, judgePromptVersions);

        for (int offset = 0; offset < cases.size(); offset += batchSize) {
            if (isCanceled(taskId)) {
                break;
            }
            List<EvalRunCase> batch = cases.subList(offset, Math.min(offset + batchSize, cases.size()));
            List<EvalRunCase> scorable = new ArrayList<>();
            for (EvalRunCase evalCase : batch) {
                if (contexts(evalCase, topN, maxChars).isEmpty()) {
                    skipped++;
                    saveError(taskId, evalCase, "检索上下文为空，跳过语义评分");
                } else {
                    scorable.add(evalCase);
                }
            }
            if (!scorable.isEmpty()) {
                try {
                    EvalSemanticScoreResponse response = client.score(endpoint,
                            buildRequest(task.getRunId(), scorable, topN, maxChars, judgePrompts), timeoutMs);
                    judgeModel = response.getJudgeModel();
                    judgeVersion = response.getJudgeVersion();
                    promptHash = response.getPromptHash();
                    promptFingerprint = response.getPromptFingerprint();
                    fingerprintVersion = response.getFingerprintVersion();
                    ragasVersion = response.getRagasVersion();
                    int[] counted = saveScores(taskId, task.getRunId(), scorable, response);
                    scored += counted[0];
                    failed += counted[1];
                } catch (Exception e) {
                    failed += scorable.size();
                    lastError = e.getMessage();
                    log.warn("语义评分批次失败: taskId={}, offset={}, reason={}", taskId, offset, e.getMessage());
                }
            }
            processed += batch.size();
            taskMapper.update(null, new LambdaUpdateWrapper<EvalSemanticTask>()
                    .eq(EvalSemanticTask::getId, taskId)
                    .set(EvalSemanticTask::getProcessedCases, processed)
                    .set(EvalSemanticTask::getScoredCases, scored)
                    .set(EvalSemanticTask::getSkippedCases, skipped)
                    .set(EvalSemanticTask::getFailedCases, failed)
                    .set(EvalSemanticTask::getJudgeModel, judgeModel)
                    .set(EvalSemanticTask::getJudgeVersion, judgeVersion)
                    .set(EvalSemanticTask::getPromptHash, promptHash)
                    .set(EvalSemanticTask::getPromptFingerprint, promptFingerprint)
                    .set(EvalSemanticTask::getFingerprintVersion, fingerprintVersion)
                    .set(EvalSemanticTask::getRagasVersion, ragasVersion)
                    .set(EvalSemanticTask::getErrorMessage, lastError));
        }

        boolean canceled = isCanceled(taskId);
        String finalState = canceled ? "CANCELED" : (scored > 0 ? "SUCCESS" : "FAILED");
        String error = canceled ? null
                : (scored > 0 ? null : (lastError == null ? "没有任何 Case 评分成功" : lastError));
        taskMapper.update(null, new LambdaUpdateWrapper<EvalSemanticTask>()
                .eq(EvalSemanticTask::getId, taskId)
                .in(EvalSemanticTask::getState, "PENDING", "RUNNING")
                .set(EvalSemanticTask::getState, finalState)
                .set(EvalSemanticTask::getProcessedCases, processed)
                .set(EvalSemanticTask::getScoredCases, scored)
                .set(EvalSemanticTask::getSkippedCases, skipped)
                .set(EvalSemanticTask::getFailedCases, failed)
                .set(EvalSemanticTask::getJudgeModel, judgeModel)
                .set(EvalSemanticTask::getJudgeVersion, judgeVersion)
                .set(EvalSemanticTask::getPromptHash, promptHash)
                .set(EvalSemanticTask::getPromptFingerprint, promptFingerprint)
                .set(EvalSemanticTask::getFingerprintVersion, fingerprintVersion)
                .set(EvalSemanticTask::getRagasVersion, ragasVersion)
                .set(EvalSemanticTask::getErrorMessage, error)
                .set(EvalSemanticTask::getFinishedAt, LocalDateTime.now()));
        cancelFlags.remove(taskId);
        log.info("语义评分任务结束: taskId={}, state={}, scored={}, failed={}, skipped={}",
                taskId, finalState, scored, failed, skipped);
    }

    private EvalSemanticScoreRequest buildRequest(Long runId, List<EvalRunCase> cases,
                                                  int topN, int maxChars, Map<String, String> judgePrompts) {
        List<EvalSemanticScoreRequest.CaseItem> items = new ArrayList<>();
        for (EvalRunCase evalCase : cases) {
            items.add(EvalSemanticScoreRequest.CaseItem.builder()
                    .caseId(evalCase.getCaseId())
                    .question(evalCase.getQuery())
                    .answer(evalCase.getGeneratedAnswer())
                    .contexts(contexts(evalCase, topN, maxChars))
                    .reference(evalCase.getReferenceAnswer())
                    .build());
        }
        return EvalSemanticScoreRequest.builder()
                .cases(items)
                .metrics(METRICS)
                .judgePrompts(judgePrompts.isEmpty() ? null : judgePrompts)
                .build();
    }

    /**
     * 读取判官提示词覆写层（全局 + 指标级）。
     *
     * <p>空内容表示不覆写：命令层默认就是空版本，避免为了「没写覆写」也强行拼一段文字。
     * 同时记录每个 prompt key 的 APPLIED 版本号，落库后能追溯指纹由哪一版指令产生。</p>
     */
    private Map<String, String> loadJudgePrompts(Map<String, String> versions) {
        Map<String, String> overlays = new LinkedHashMap<>();
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("eval.judge.overlay", "global");
        for (String metric : METRICS) {
            keys.put("eval.judge." + metric + ".overlay", metric);
        }
        for (Map.Entry<String, String> entry : keys.entrySet()) {
            String text = promptValueProvider.getText(entry.getKey(), "");
            if (text != null && !text.isBlank()) {
                overlays.put(entry.getValue(), text.trim());
            }
            try {
                Integer versionNo = promptService.resolveVersionNo(entry.getKey());
                if (versionNo != null) {
                    versions.put(entry.getKey(), String.valueOf(versionNo));
                }
            } catch (Exception e) {
                // 版本号只用于事后追溯，读不到不影响评分本身
                log.debug("读取 Prompt 版本号失败: key={}, reason={}", entry.getKey(), e.getMessage());
            }
        }
        return overlays;
    }

    /**
     * 覆写层版本落库：走实体更新以复用 JSONB typeHandler，
     * UpdateWrapper 的 set 不会带上字段级 typeHandler，直接写 JSONB 会报类型不匹配。
     */
    private void persistJudgePromptVersions(Long taskId, Map<String, String> versions) {
        EvalSemanticTask meta = new EvalSemanticTask();
        meta.setId(taskId);
        meta.setJudgePromptVersions(versions);
        taskMapper.updateById(meta);
    }

    /** 取最终生效的检索结果作为判官上下文，与生产链路展示一致。 */
    private List<String> contexts(EvalRunCase evalCase, int topN, int maxChars) {
        RecallTestResponse snapshot = evalCase.getResultSnapshot();
        List<RecallTestResponse.RecallResultItem> items = List.of();
        if (snapshot != null && snapshot.getResults() != null) {
            items = snapshot.getResults().getFinalResults();
            if (items == null || items.isEmpty()) {
                items = snapshot.getResults().getFusion();
            }
        }
        if (items == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (RecallTestResponse.RecallResultItem item : items) {
            if (result.size() >= topN) {
                break;
            }
            String content = item.getContent();
            if (content == null || content.isBlank()) {
                continue;
            }
            String trimmed = content.trim();
            result.add(trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars));
        }
        return result;
    }

    /** 落库单批分数，返回 [评分成功数, 失败数]。 */
    private int[] saveScores(Long taskId, Long runId, List<EvalRunCase> cases,
                             EvalSemanticScoreResponse response) {
        Map<Long, EvalSemanticScoreResponse.CaseResult> byCase = new ConcurrentHashMap<>();
        if (response.getResults() != null) {
            for (EvalSemanticScoreResponse.CaseResult result : response.getResults()) {
                if (result.getCaseId() != null) {
                    byCase.put(result.getCaseId(), result);
                }
            }
        }
        int scored = 0;
        int failed = 0;
        for (EvalRunCase evalCase : cases) {
            EvalSemanticScoreResponse.CaseResult result = byCase.get(evalCase.getCaseId());
            if (result == null) {
                failed++;
                saveError(taskId, evalCase, "侧车未返回该 Case 的评分");
                continue;
            }
            if (result.getError() != null && !result.getError().isBlank()) {
                failed++;
                saveError(taskId, evalCase, result.getError());
                continue;
            }
            int rows = 0;
            if (result.getScores() != null) {
                for (Map.Entry<String, Double> entry : result.getScores().entrySet()) {
                    if (entry.getValue() == null || !METRICS.contains(entry.getKey())) {
                        continue;
                    }
                    scoreMapper.insert(EvalRunSemanticCase.builder()
                            .taskId(taskId)
                            .runId(runId)
                            .caseId(evalCase.getCaseId())
                            .metric(entry.getKey())
                            .score(entry.getValue())
                            .createdAt(LocalDateTime.now())
                            .build());
                    rows++;
                }
            }
            if (rows > 0) {
                scored++;
            } else {
                failed++;
                saveError(taskId, evalCase, "该 Case 所有指标均未返回有效分数");
            }
        }
        return new int[]{scored, failed};
    }

    private void saveError(Long taskId, EvalRunCase evalCase, String message) {
        scoreMapper.insert(EvalRunSemanticCase.builder()
                .taskId(taskId)
                .runId(evalCase.getRunId())
                .caseId(evalCase.getCaseId())
                .metric("error")
                .detail(Objects.toString(message, "未知错误"))
                .createdAt(LocalDateTime.now())
                .build());
    }

    private boolean isCanceled(Long taskId) {
        AtomicBoolean flag = cancelFlags.get(taskId);
        if (flag != null && flag.get()) {
            return true;
        }
        EvalSemanticTask task = taskMapper.selectById(taskId);
        return task == null || "CANCELED".equals(task.getState());
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
