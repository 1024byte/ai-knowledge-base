package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.dto.RecallTestRequest;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalCase;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.mapper.EvalCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentChunkMapper;
import dev.langchain4j.data.segment.TextSegment;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** 串行执行评测 Run，并逐条持久化 Case 结果。 */
@Slf4j
@Service
public class EvalRunExecutor {

    private final EvalRunMapper runMapper;
    private final EvalCaseMapper caseMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final KnowledgeDocumentChunkMapper chunkMapper;
    private final RecallTestService recallTestService;
    private final EvalAnswerGenerator answerGenerator;
    private final ThreadPoolTaskExecutor taskExecutor;

    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    public EvalRunExecutor(EvalRunMapper runMapper,
                           EvalCaseMapper caseMapper,
                           EvalRunCaseMapper runCaseMapper,
                           KnowledgeDocumentChunkMapper chunkMapper,
                           RecallTestService recallTestService,
                           EvalAnswerGenerator answerGenerator,
                           @Qualifier("evalTaskExecutor") ThreadPoolTaskExecutor taskExecutor) {
        this.runMapper = runMapper;
        this.caseMapper = caseMapper;
        this.runCaseMapper = runCaseMapper;
        this.chunkMapper = chunkMapper;
        this.recallTestService = recallTestService;
        this.answerGenerator = answerGenerator;
        this.taskExecutor = taskExecutor;
    }

    public void submit(Long runId) {
        taskExecutor.execute(() -> execute(runId));
    }

    public void requestCancel(Long runId) {
        cancelFlags.computeIfAbsent(runId, ignored -> new AtomicBoolean()).set(true);
    }

    /** 供线程池任务及单元测试直接调用。 */
    public void execute(Long runId) {
        AtomicBoolean cancelFlag = cancelFlags.computeIfAbsent(runId, ignored -> new AtomicBoolean());
        long executionStart = System.currentTimeMillis();
        try {
            EvalRun run = runMapper.selectById(runId);
            if (run == null || "CANCELED".equals(run.getState())) {
                return;
            }
            if (!"PENDING".equals(run.getState()) && !"RUNNING".equals(run.getState())) {
                return;
            }

            LocalDateTime startedAt = run.getStartedAt() == null ? LocalDateTime.now() : run.getStartedAt();
            if ("PENDING".equals(run.getState())) {
                EvalRun running = new EvalRun();
                running.setId(runId);
                running.setState("RUNNING");
                running.setStartedAt(startedAt);
                int updated = runMapper.update(running, new LambdaUpdateWrapper<EvalRun>()
                        .eq(EvalRun::getId, runId)
                        .eq(EvalRun::getState, "PENDING"));
                if (updated == 0) {
                    return;
                }
            }

            List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                    .eq(EvalCase::getDatasetId, run.getDatasetId())
                    .eq(EvalCase::getIsDeleted, 0)
                    .orderByAsc(EvalCase::getSortOrder)
                    .orderByAsc(EvalCase::getId));

            List<EvalMetricsCalculator.CaseMetrics> successfulMetrics = new ArrayList<>();
            List<EvalMetricsCalculator.ChunkCaseMetrics> successfulChunkMetrics = new ArrayList<>();
            List<EvalMetricsCalculator.ChunkCaseMetrics> successfulContentMetrics = new ArrayList<>();
            List<Double> successfulAnswerRecalls = new ArrayList<>();
            List<Long> successfulTimes = new ArrayList<>();
            // 分阶段耗时样本：改写 / 向量 / BM25 / 重排，未启用的阶段不会出现
            Map<String, List<Long>> stageSamples = new LinkedHashMap<>();
            long rewriteAppliedCount = 0;

            // 预加载标注切片与同文档相邻切片：内容级口径需要文本做重叠加判定，避免逐条查库
            Map<Long, KnowledgeDocumentChunk> annotatedChunks = loadAnnotatedChunks(cases);
            Map<String, KnowledgeDocumentChunk> chunksByDocIndex = loadNeighborChunks(annotatedChunks.values());
            long rewriteEffectiveCount = 0;
            long rewriteFallbackCount = 0;
            Map<String, Integer> rewritePathDistribution = new HashMap<>();
            Map<String, Integer> rewriteStrategyDistribution = new HashMap<>();
            int successCount = 0;
            int failedCount = 0;
            int progress = 0;

            for (EvalCase evalCase : cases) {
                if (isCanceled(runId, cancelFlag)) {
                    break;
                }
                try {
                    RecallTestResponse response = recallTestService.run(
                            buildRequest(run, evalCase), run.getParamSnapshot());
                    EvalMetricsCalculator.CaseMetrics metrics = EvalMetricsCalculator.caseMetrics(
                            response, evalCase.getRelevantDocumentIds());
                    EvalMetricsCalculator.ChunkCaseMetrics chunkMetrics =
                            EvalMetricsCalculator.chunkCaseMetrics(response, evalCase.getRelevantChunkIds());
                    EvalContentMatcher.GoldSet goldSet = buildGoldTexts(
                            evalCase.getRelevantChunkIds(), annotatedChunks, chunksByDocIndex);
                    EvalMetricsCalculator.ChunkCaseMetrics contentMetrics =
                            EvalMetricsCalculator.contentCaseMetrics(response, goldSet);
                    long totalMs = response.getTotalMs() == null ? 0L : response.getTotalMs();

                    // 生成层评测：仅当开启开关且 Case 有标准答案时执行
                    String generatedAnswer = null;
                    Double answerRecall = null;
                    if (Boolean.TRUE.equals(run.getConfigSnapshot().getEnableAnswerGeneration())
                            && evalCase.getReferenceAnswer() != null
                            && !evalCase.getReferenceAnswer().isBlank()) {
                        try {
                            List<TextSegment> segments = buildSegmentsFromResponse(response);
                            generatedAnswer = answerGenerator.generateAnswer(
                                    evalCase.getQuery(), segments, run.getKbId(), "answer:run-" + runId);
                            answerRecall = answerGenerator.calculateAnswerRecall(
                                    generatedAnswer, evalCase.getReferenceAnswer());
                        } catch (Exception e) {
                            log.warn("评测答案生成异常: runId={}, caseId={}", runId, evalCase.getId(), e);
                        }
                    }

                    runCaseMapper.insert(EvalRunCase.builder()
                            .runId(runId)
                            .caseId(evalCase.getId())
                            .query(evalCase.getQuery())
                            .tags(copy(evalCase.getTags()))
                            .relevantDocumentIds(evalCase.getRelevantDocumentIds())
                            .relevantChunkIds(copy(evalCase.getRelevantChunkIds()))
                            .hitLevel(chunkMetrics == null ? "DOCUMENT" : "CHUNK")
                            .sortOrder(evalCase.getSortOrder())
                            .firstHitRank(metrics.firstHitRank())
                            .hitAtK(metrics.hitAtK())
                            .recallAt5(metrics.recallAt(5))
                            .ndcgAt10(metrics.ndcgAt(10))
                            .mrr(metrics.mrr())
                            .chunkFirstHitRank(chunkMetrics == null ? null : chunkMetrics.firstHitRank())
                            .chunkHitAtK(chunkMetrics == null ? null : chunkMetrics.hitAtK())
                            .chunkRecallAt5(chunkMetrics == null ? null : chunkMetrics.recallAt(5))
                            .chunkNdcgAt10(chunkMetrics == null ? null : chunkMetrics.ndcgAt(10))
                            .chunkMrr(chunkMetrics == null ? null : chunkMetrics.mrr())
                            .contentFirstHitRank(contentMetrics == null ? null : contentMetrics.firstHitRank())
                            .contentHitAtK(contentMetrics == null ? null : contentMetrics.hitAtK())
                            .contentRecallAt5(contentMetrics == null ? null : contentMetrics.recallAt(5))
                            .contentNdcgAt10(contentMetrics == null ? null : contentMetrics.ndcgAt(10))
                            .contentMrr(contentMetrics == null ? null : contentMetrics.mrr())
                            .generatedAnswer(generatedAnswer)
                            .referenceAnswer(evalCase.getReferenceAnswer())
                            .answerRecall(answerRecall)
                            .totalMs(totalMs)
                            .rewriteMs(response.getRewriteMs())
                            .vectorMs(response.getVectorMs())
                            .bm25Ms(response.getBm25Ms())
                            .rerankMs(response.getRerankMs())
                            .rewritePath(response.getRewritePath())
                            .rewrittenQuery(response.getRewrittenQuery())
                            .retrievedDocumentIds(metrics.retrievedDocumentIds())
                            .retrievedScores(metrics.retrievedScores())
                            .resultSnapshot(response)
                            .createdAt(LocalDateTime.now())
                            .build());
                    successfulMetrics.add(metrics);
                    if (chunkMetrics != null) {
                        successfulChunkMetrics.add(chunkMetrics);
                    }
                    if (contentMetrics != null) {
                        successfulContentMetrics.add(contentMetrics);
                    }
                    if (answerRecall != null) {
                        successfulAnswerRecalls.add(answerRecall);
                    }
                    successfulTimes.add(totalMs);
                    addStageSample(stageSamples, "rewrite", response.getRewriteMs());
                    addStageSample(stageSamples, "vector", response.getVectorMs());
                    addStageSample(stageSamples, "bm25", response.getBm25Ms());
                    addStageSample(stageSamples, "rerank", response.getRerankMs());
                    if (Boolean.TRUE.equals(response.getRewriteApplied())) {
                        rewriteAppliedCount++;
                    }
                    if (Boolean.TRUE.equals(response.getRewriteEffective())) {
                        rewriteEffectiveCount++;
                    }
                    if ("LLM_FALLBACK".equals(response.getRewritePath())) {
                        rewriteFallbackCount++;
                    }
                    if (response.getRewritePath() != null) {
                        rewritePathDistribution.merge(response.getRewritePath(), 1, Integer::sum);
                    }
                    if (response.getRewriteStrategy() != null) {
                        rewriteStrategyDistribution.merge(response.getRewriteStrategy(), 1, Integer::sum);
                    }
                    successCount++;
                } catch (Exception e) {
                    log.warn("评测 Case 失败: runId={}, caseId={}", runId, evalCase.getId(), e);
                    runCaseMapper.insert(EvalRunCase.builder()
                            .runId(runId)
                            .caseId(evalCase.getId())
                            .query(evalCase.getQuery())
                            .tags(copy(evalCase.getTags()))
                            .relevantDocumentIds(evalCase.getRelevantDocumentIds())
                            .relevantChunkIds(copy(evalCase.getRelevantChunkIds()))
                            .hitLevel(evalCase.getRelevantChunkIds() == null
                                    || evalCase.getRelevantChunkIds().isEmpty() ? "DOCUMENT" : "CHUNK")
                            .sortOrder(evalCase.getSortOrder())
                            .errorMessage(errorMessage(e))
                            .createdAt(LocalDateTime.now())
                            .build());
                    failedCount++;
                }
                progress++;
                updateProgress(runId, progress, successCount, failedCount);
            }

            EvalMetricsSummary summary = EvalMetricsCalculator.aggregateWithChunk(
                    successfulMetrics, successfulChunkMetrics, successfulContentMetrics, successfulTimes,
                    rewriteAppliedCount, rewriteEffectiveCount, rewriteFallbackCount,
                    rewritePathDistribution, rewriteStrategyDistribution, failedCount);
            if (summary != null) {
                EvalMetricsCalculator.StageLatency stageLatency =
                        EvalMetricsCalculator.stageLatency(stageSamples);
                summary.setStageAvgMs(stageLatency.avg());
                summary.setStageP50Ms(stageLatency.p50());
                summary.setStageP95Ms(stageLatency.p95());
                if (!successfulAnswerRecalls.isEmpty()) {
                    double sum = 0;
                    for (Double recall : successfulAnswerRecalls) {
                        sum += recall;
                    }
                    summary.setAnswerRecall(Math.round(sum / successfulAnswerRecalls.size() * 10000.0) / 10000.0);
                    summary.setAnswerEvaluatedCount(successfulAnswerRecalls.size());
                }
            }
            boolean canceled = isCanceled(runId, cancelFlag);
            LocalDateTime finishedAt = LocalDateTime.now();
            EvalRun finished = new EvalRun();
            finished.setId(runId);
            finished.setState(canceled ? "CANCELED" : "SUCCESS");
            finished.setMetricsSummary(summary);
            finished.setHitRateAt5(summary == null ? null : summary.getHitRate().get("5"));
            finished.setAvgMs(summary == null ? null : summary.getAvgMs());
            finished.setTotalMs(System.currentTimeMillis() - executionStart);
            finished.setFinishedAt(finishedAt);
            if (canceled) {
                runMapper.updateById(finished);
            } else {
                runMapper.update(finished, new LambdaUpdateWrapper<EvalRun>()
                        .eq(EvalRun::getId, runId)
                        .ne(EvalRun::getState, "CANCELED"));
            }
            log.info("评测运行完成: runId={}, state={}, success={}, failed={}",
                    runId, finished.getState(), successCount, failedCount);
        } catch (Exception e) {
            log.error("评测运行失败: runId={}", runId, e);
            EvalRun failed = new EvalRun();
            failed.setId(runId);
            failed.setState("FAILED");
            failed.setErrorMessage(errorMessage(e));
            failed.setTotalMs(System.currentTimeMillis() - executionStart);
            failed.setFinishedAt(LocalDateTime.now());
            runMapper.update(failed, new LambdaUpdateWrapper<EvalRun>()
                    .eq(EvalRun::getId, runId)
                    .ne(EvalRun::getState, "CANCELED"));
        } finally {
            cancelFlags.remove(runId);
        }
    }

    /** 批量加载所有 Case 标注的证据切片。 */
    private Map<Long, KnowledgeDocumentChunk> loadAnnotatedChunks(List<EvalCase> cases) {
        Set<Long> ids = new LinkedHashSet<>();
        for (EvalCase evalCase : cases) {
            if (evalCase.getRelevantChunkIds() != null) {
                ids.addAll(evalCase.getRelevantChunkIds());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, KnowledgeDocumentChunk> result = new LinkedHashMap<>();
        for (KnowledgeDocumentChunk chunk : chunkMapper.selectBatchIds(ids)) {
            result.put(chunk.getId(), chunk);
        }
        return result;
    }

    /** 记录一个阶段的耗时样本，空值表示该阶段未启用。 */
    private void addStageSample(Map<String, List<Long>> samples, String stage, Long value) {
        if (value == null) {
            return;
        }
        samples.computeIfAbsent(stage, ignored -> new ArrayList<>()).add(value);
    }

    /** 批量加载标注切片所在文档的全部启用切片，按 documentId:chunkIndex 建索引。 */
    private Map<String, KnowledgeDocumentChunk> loadNeighborChunks(
            java.util.Collection<KnowledgeDocumentChunk> annotatedChunks) {
        Set<Long> documentIds = new LinkedHashSet<>();
        for (KnowledgeDocumentChunk chunk : annotatedChunks) {
            if (chunk.getDocumentId() != null) {
                documentIds.add(chunk.getDocumentId());
            }
        }
        if (documentIds.isEmpty()) {
            return Map.of();
        }
        List<KnowledgeDocumentChunk> all = chunkMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocumentChunk>()
                        .in(KnowledgeDocumentChunk::getDocumentId, documentIds)
                        .eq(KnowledgeDocumentChunk::getEnabled, true));
        Map<String, KnowledgeDocumentChunk> byIndex = new HashMap<>();
        for (KnowledgeDocumentChunk chunk : all) {
            byIndex.put(chunk.getDocumentId() + ":" + chunk.getChunkIndex(), chunk);
        }
        return byIndex;
    }

    /**
     * 构建内容级口径的 gold 集：标注切片 + 相邻重叠副本。
     *
     * <p>重叠切分会把答案句复制到 chunk_index±1 的相邻块，两者文本存在大段公共片段，
     * 这里据此自动把副本并入 gold 集，避免命中副本被判为未命中。</p>
     */
    private EvalContentMatcher.GoldSet buildGoldTexts(List<Long> annotatedIds,
                                                      Map<Long, KnowledgeDocumentChunk> annotatedChunks,
                                                      Map<String, KnowledgeDocumentChunk> chunksByDocIndex) {
        Map<Long, String> annotated = new LinkedHashMap<>();
        if (annotatedIds == null || annotatedIds.isEmpty()) {
            return EvalContentMatcher.expandGoldSet(annotated, Map.of());
        }
        for (Long id : annotatedIds) {
            KnowledgeDocumentChunk chunk = annotatedChunks.get(id);
            if (chunk != null && chunk.getText() != null) {
                annotated.put(id, chunk.getText());
            }
        }
        if (annotated.isEmpty()) {
            return EvalContentMatcher.expandGoldSet(annotated, Map.of());
        }
        Map<Long, String> candidates = new LinkedHashMap<>();
        for (Long id : annotated.keySet()) {
            KnowledgeDocumentChunk chunk = annotatedChunks.get(id);
            for (int delta : new int[]{-1, 1}) {
                KnowledgeDocumentChunk neighbor = chunksByDocIndex.get(
                        chunk.getDocumentId() + ":" + (chunk.getChunkIndex() + delta));
                if (neighbor != null && neighbor.getText() != null) {
                    candidates.putIfAbsent(neighbor.getId(), neighbor.getText());
                }
            }
        }
        return EvalContentMatcher.expandGoldSet(annotated, candidates);
    }

    private RecallTestRequest buildRequest(EvalRun run, EvalCase evalCase) {        EvalRunConfig config = run.getConfigSnapshot();
        return RecallTestRequest.builder()
                .query(evalCase.getQuery())
                .kbIds(List.of(run.getKbId()))
                .documentIds(List.of())
                .strategy(config.getStrategy())
                .topK(config.getTopK())
                .threshold(config.getThreshold())
                .bm25Threshold(config.getBm25Threshold())
                .rrfK(config.getRrfK())
                .enableRerank(Boolean.TRUE.equals(config.getEnableRerank()))
                .rerankStage(config.getRerankStage())
                .rerankThreshold(config.getRerankThreshold())
                .rerankMaxDocs(config.getRerankMaxDocs())
                .candidateMultiplier(config.getCandidateMultiplier())
                .maxCandidates(config.getMaxCandidates())
                .topN(config.getTopN())
                .enableRewrite(config.getEnableRewrite())
                .excludeKeywords(copy(config.getExcludeKeywords()))
                .build();
    }

    /**
     * 从召回测试响应中重建 TextSegment 列表，用于答案生成。
     *
     * <p>需要保留 parent_chunk_id 元数据，以便 AutoMergeService 正确合并父块。</p>
     */
    private List<TextSegment> buildSegmentsFromResponse(RecallTestResponse response) {
        if (response == null || response.getResults() == null
                || response.getResults().getFinalResults() == null
                || response.getResults().getFinalResults().isEmpty()) {
            return List.of();
        }
        List<RecallTestResponse.RecallResultItem> items = response.getResults().getFinalResults();
        Set<Long> chunkIds = new LinkedHashSet<>();
        for (RecallTestResponse.RecallResultItem item : items) {
            if (item.getChunkId() != null) {
                chunkIds.add(item.getChunkId());
            }
        }
        if (chunkIds.isEmpty()) {
            return List.of();
        }
        Map<Long, KnowledgeDocumentChunk> chunkMap = new HashMap<>();
        for (KnowledgeDocumentChunk chunk : chunkMapper.selectBatchIds(chunkIds)) {
            chunkMap.put(chunk.getId(), chunk);
        }
        List<TextSegment> segments = new ArrayList<>();
        for (RecallTestResponse.RecallResultItem item : items) {
            KnowledgeDocumentChunk chunk = chunkMap.get(item.getChunkId());
            if (chunk == null || chunk.getText() == null) {
                continue;
            }
            dev.langchain4j.data.document.Metadata metadata = new dev.langchain4j.data.document.Metadata();
            metadata.put("source", item.getSource() == null ? "未知来源" : item.getSource());
            metadata.put("document_id", item.getDocumentId());
            if (chunk.getParentChunkId() != null) {
                metadata.put("parent_chunk_id", chunk.getParentChunkId());
            }
            segments.add(TextSegment.from(chunk.getText(), metadata));
        }
        return segments;
    }

    private boolean isCanceled(Long runId, AtomicBoolean cancelFlag) {
        if (cancelFlag.get()) {
            return true;
        }
        EvalRun current = runMapper.selectById(runId);
        return current == null || "CANCELED".equals(current.getState());
    }

    private void updateProgress(Long runId, int progress, int successCount, int failedCount) {
        EvalRun update = new EvalRun();
        update.setId(runId);
        update.setProgress(progress);
        update.setSuccessCount(successCount);
        update.setFailedCount(failedCount);
        runMapper.updateById(update);
    }

    private <T> List<T> copy(List<T> values) {
        return values == null ? List.of() : new ArrayList<>(values);
    }

    private String errorMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName()
                : e.getMessage();
    }
}
