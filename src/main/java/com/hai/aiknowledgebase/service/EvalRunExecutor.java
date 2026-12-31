package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.dto.RecallTestRequest;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalAnswerSource;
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
import com.hai.aiknowledgebase.retrieve.RefusalDecider;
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
    private final RefusalDecider refusalDecider;
    private final PromptValueProvider promptValueProvider;
    private final ThreadPoolTaskExecutor taskExecutor;

    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    /** 未配置 rag.refusal 提示词时的兜底拒答文案 */
    private static final String DEFAULT_REFUSAL_TEXT = "根据提供的文档，没有找到相关信息。";

    public EvalRunExecutor(EvalRunMapper runMapper,
                           EvalCaseMapper caseMapper,
                           EvalRunCaseMapper runCaseMapper,
                           KnowledgeDocumentChunkMapper chunkMapper,
                           RecallTestService recallTestService,
                           EvalAnswerGenerator answerGenerator,
                           RefusalDecider refusalDecider,
                           PromptValueProvider promptValueProvider,
                           @Qualifier("evalTaskExecutor") ThreadPoolTaskExecutor taskExecutor) {
        this.runMapper = runMapper;
        this.caseMapper = caseMapper;
        this.runCaseMapper = runCaseMapper;
        this.chunkMapper = chunkMapper;
        this.recallTestService = recallTestService;
        this.answerGenerator = answerGenerator;
        this.refusalDecider = refusalDecider;
        this.promptValueProvider = promptValueProvider;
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
            List<Long> successfulTimes = new ArrayList<>();
            // 分阶段耗时样本：改写 / 向量 / BM25 / 重排，未启用的阶段不会出现
            Map<String, List<Long>> stageSamples = new LinkedHashMap<>();

            // 预加载标注切片与同文档相邻切片：内容级口径需要文本做重叠加判定，避免逐条查库
            Map<Long, KnowledgeDocumentChunk> annotatedChunks = loadAnnotatedChunks(cases);
            Map<String, KnowledgeDocumentChunk> chunksByDocIndex = loadNeighborChunks(annotatedChunks.values());
            long rewriteEffectiveCount = 0;
            long rewriteFallbackCount = 0;
            Map<String, Integer> rewritePathDistribution = new HashMap<>();
            int successCount = 0;
            int failedCount = 0;
            int progress = 0;
            // 拒答评估计数：负样本（tags 含 no-answer）与正样本分开统计
            int negativeCaseCount = 0;
            int negativeRefusedCount = 0;
            int positiveCaseCount = 0;
            int falseRefusalCount = 0;
            // 题型分项：只统计有检索指标的正样本，负样本统一进入拒答统计
            Map<String, List<EvalMetricsCalculator.CaseMetrics>> typeMetrics = new LinkedHashMap<>();
            Map<String, List<Long>> typeTimes = new LinkedHashMap<>();

            for (EvalCase evalCase : cases) {
                if (isCanceled(runId, cancelFlag)) {
                    break;
                }
                boolean negativeCase = EvalDatasetService.isNegativeCase(evalCase.getTags());
                try {
                    RecallTestResponse response = recallTestService.run(
                            buildRequest(run, evalCase), run.getParamSnapshot());
                    // 负样本不参与检索质量指标，仅用于测量系统级拒答
                    EvalMetricsCalculator.CaseMetrics metrics = negativeCase ? null
                            : EvalMetricsCalculator.caseMetrics(response, evalCase.getRelevantDocumentIds());
                    EvalMetricsCalculator.ChunkCaseMetrics chunkMetrics = negativeCase ? null
                            : EvalMetricsCalculator.chunkCaseMetrics(response, evalCase.getRelevantChunkIds());
                    EvalContentMatcher.GoldSet goldSet = negativeCase ? null : buildGoldTexts(
                            evalCase.getRelevantChunkIds(), annotatedChunks, chunksByDocIndex);
                    EvalMetricsCalculator.ChunkCaseMetrics contentMetrics = negativeCase ? null
                            : EvalMetricsCalculator.contentCaseMetrics(response, goldSet);
                    long totalMs = response.getTotalMs() == null ? 0L : response.getTotalMs();
                    if (metrics != null) {
                        String typeKey = caseTypeKey(evalCase.getCaseType());
                        typeMetrics.computeIfAbsent(typeKey, key -> new ArrayList<>()).add(metrics);
                        typeTimes.computeIfAbsent(typeKey, key -> new ArrayList<>()).add(totalMs);
                    }

                    // 系统级拒答判定：评测链路由运行配置强制开启，阈值读取参数管理
                    RefusalDecider.Decision refusal = refusalDecider.decide(
                            Boolean.TRUE.equals(run.getConfigSnapshot().getEnableRefusal()),
                            finalResultCount(response),
                            topRerankScore(response),
                            topVectorScore(response));
                    boolean refused = refusal.refused();

                    // 生成层：拒答时直接写入拒答文案；否则仅在开关开启且有标准答案时生成。
                    // 生成结果只用于人工评分底稿与外部语义评测，不再计算字面覆盖率指标。
                    String generatedAnswer = null;
                    List<EvalAnswerSource> answerSources = List.of();
                    if (refused) {
                        generatedAnswer = refusalText();
                    } else if (Boolean.TRUE.equals(run.getConfigSnapshot().getEnableAnswerGeneration())
                            && evalCase.getReferenceAnswer() != null
                            && !evalCase.getReferenceAnswer().isBlank()) {
                        // 不吞异常：答案生成失败（模型未配置 / 调用报错）直接让该 Case 失败并记录原因
                        List<TextSegment> segments = buildSegmentsFromResponse(response);
                        EvalAnswerGenerator.GeneratedAnswer generated = answerGenerator.generateAnswer(
                                evalCase.getQuery(), segments, run.getKbId(), "answer:run-" + runId);
                        if (generated != null) {
                            generatedAnswer = generated.text();
                            answerSources = generated.sources();
                        }
                    }

                    if (negativeCase) {
                        negativeCaseCount++;
                        if (refused) {
                            negativeRefusedCount++;
                        }
                    } else {
                        positiveCaseCount++;
                        if (refused) {
                            falseRefusalCount++;
                        }
                    }

                    runCaseMapper.insert(EvalRunCase.builder()
                            .runId(runId)
                            .caseId(evalCase.getId())
                            .query(evalCase.getQuery())
                            .caseType(evalCase.getCaseType())
                            .tags(copy(evalCase.getTags()))
                            .relevantDocumentIds(evalCase.getRelevantDocumentIds())
                            .relevantChunkIds(copy(evalCase.getRelevantChunkIds()))
                            .hitLevel(negativeCase ? "NEGATIVE" : (chunkMetrics == null ? "DOCUMENT" : "CHUNK"))
                            .sortOrder(evalCase.getSortOrder())
                            .firstHitRank(metrics == null ? null : metrics.firstHitRank())
                            .hitAtK(metrics == null ? null : metrics.hitAtK())
                            .recallAt5(metrics == null ? null : metrics.recallAt(5))
                            .ndcgAt10(metrics == null ? null : metrics.ndcgAt(10))
                            .mrr(metrics == null ? null : metrics.mrr())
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
                            .answerSources(answerSources)
                            .referenceAnswer(evalCase.getReferenceAnswer())
                            .refused(refused ? Boolean.TRUE : null)
                            .refusalReason(refusal.reason())
                            .totalMs(totalMs)
                            .rewriteMs(response.getRewriteMs())
                            .vectorMs(response.getVectorMs())
                            .bm25Ms(response.getBm25Ms())
                            .rerankMs(response.getRerankMs())
                            .rewritePath(response.getRewritePath())
                            .rewrittenQuery(response.getRewrittenQuery())
                            .retrievedDocumentIds(metrics == null ? List.of() : metrics.retrievedDocumentIds())
                            .retrievedScores(metrics == null ? List.of() : metrics.retrievedScores())
                            .resultSnapshot(response)
                            .createdAt(LocalDateTime.now())
                            .build());
                    if (metrics != null) {
                        successfulMetrics.add(metrics);
                    }
                    if (chunkMetrics != null) {
                        successfulChunkMetrics.add(chunkMetrics);
                    }
                    if (contentMetrics != null) {
                        successfulContentMetrics.add(contentMetrics);
                    }
                    successfulTimes.add(totalMs);
                    addStageSample(stageSamples, "rewrite", response.getRewriteMs());
                    addStageSample(stageSamples, "vector", response.getVectorMs());
                    addStageSample(stageSamples, "bm25", response.getBm25Ms());
                    addStageSample(stageSamples, "rerank", response.getRerankMs());
                    if (Boolean.TRUE.equals(response.getRewriteEffective())) {
                        rewriteEffectiveCount++;
                    }
                    if ("LLM_FALLBACK".equals(response.getRewritePath())) {
                        rewriteFallbackCount++;
                    }
                    if (response.getRewritePath() != null) {
                        rewritePathDistribution.merge(response.getRewritePath(), 1, Integer::sum);
                    }
                    successCount++;
                } catch (Exception e) {
                    log.warn("评测 Case 失败: runId={}, caseId={}", runId, evalCase.getId(), e);
                    runCaseMapper.insert(EvalRunCase.builder()
                            .runId(runId)
                            .caseId(evalCase.getId())
                            .query(evalCase.getQuery())
                            .caseType(evalCase.getCaseType())
                            .tags(copy(evalCase.getTags()))
                            .relevantDocumentIds(evalCase.getRelevantDocumentIds())
                            .relevantChunkIds(copy(evalCase.getRelevantChunkIds()))
                            .hitLevel(negativeCase ? "NEGATIVE" : (evalCase.getRelevantChunkIds() == null
                                    || evalCase.getRelevantChunkIds().isEmpty() ? "DOCUMENT" : "CHUNK"))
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
                    successCount, rewriteEffectiveCount, rewriteFallbackCount,
                    rewritePathDistribution, failedCount);
            // 全部为负样本时检索侧无指标，但仍需一个容器承载拒答评估结果
            if (summary == null && (negativeCaseCount + positiveCaseCount) > 0) {
                summary = new EvalMetricsSummary();
                summary.setSuccessCount(negativeCaseCount + positiveCaseCount);
                summary.setFailedCount(failedCount);
            }
            if (summary != null) {
                // 成功数包含负样本（负样本不参与检索指标，但确实是成功执行的 Case）
                summary.setSuccessCount(successCount);
                EvalMetricsCalculator.StageLatency stageLatency =
                        EvalMetricsCalculator.stageLatency(stageSamples);
                summary.setStageAvgMs(stageLatency.avg());
                summary.setStageP50Ms(stageLatency.p50());
                summary.setStageP95Ms(stageLatency.p95());
                // 按题型聚合：未分类 Case 归入 UNCLASSIFIED，负样本不参与
                summary.setCaseTypeMetrics(EvalMetricsCalculator.byCaseType(typeMetrics, typeTimes));
                // 拒答评估：仅负样本参与拒答准确率，正样本参与误拒率
                summary.setNegativeCaseCount(negativeCaseCount);
                summary.setNegativeRefusedCount(negativeRefusedCount);
                summary.setFalseRefusalCount(falseRefusalCount);
                summary.setRefusalEvaluatedCount(negativeCaseCount + positiveCaseCount);
                summary.setRefusalAccuracy(negativeCaseCount == 0 ? null
                        : round4((double) negativeRefusedCount / negativeCaseCount));
                summary.setFalseRefusalRate(positiveCaseCount == 0 ? null
                        : round4((double) falseRefusalCount / positiveCaseCount));
            }
            boolean canceled = isCanceled(runId, cancelFlag);
            LocalDateTime finishedAt = LocalDateTime.now();
            EvalRun finished = new EvalRun();
            finished.setId(runId);
            finished.setState(canceled ? "CANCELED" : "SUCCESS");
            finished.setMetricsSummary(summary);
            finished.setHitRateAt5(summary == null || summary.getHitRate() == null
                    ? null : summary.getHitRate().get("5"));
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

    private RecallTestRequest buildRequest(EvalRun run, EvalCase evalCase) {
        EvalRunConfig config = run.getConfigSnapshot();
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
            metadata.put("chunk_id", item.getChunkId());
            if (chunk.getParentChunkId() != null) {
                metadata.put("parent_chunk_id", chunk.getParentChunkId());
            }
            segments.add(TextSegment.from(chunk.getText(), metadata));
        }
        return segments;
    }

    /** 最终生效的检索片段数，用于拒答判定。 */
    private int finalResultCount(RecallTestResponse response) {
        if (response == null || response.getResults() == null
                || response.getResults().getFinalResults() == null) {
            return 0;
        }
        return response.getResults().getFinalResults().size();
    }

    /** top1 精排 logits，未精排时返回 null。 */
    private Double topRerankScore(RecallTestResponse response) {
        RecallTestResponse.RecallResultItem first = firstFinalItem(response);
        return first == null ? null : first.getRerankScore();
    }

    /**
     * top1 向量余弦相似度。
     *
     * <p>仅当最终结果分数口径为 cosine（纯向量检索链路）时可用；
     * RRF / BM25 口径下分数量纲不同，返回 null 由拒答判定跳过该条规则。</p>
     */
    private Double topVectorScore(RecallTestResponse response) {
        if (response == null || !"cosine".equalsIgnoreCase(response.getScoreType())) {
            return null;
        }
        RecallTestResponse.RecallResultItem first = firstFinalItem(response);
        return first == null ? null : first.getScore();
    }

    private RecallTestResponse.RecallResultItem firstFinalItem(RecallTestResponse response) {
        if (response == null || response.getResults() == null
                || response.getResults().getFinalResults() == null
                || response.getResults().getFinalResults().isEmpty()) {
            return null;
        }
        return response.getResults().getFinalResults().get(0);
    }

    /** 拒答文案：优先取 Prompt 管理中的 rag.refusal，未配置时使用兜底文案。 */
    private String refusalText() {
        String text = promptValueProvider.getText("rag.refusal", DEFAULT_REFUSAL_TEXT);
        return text == null || text.isBlank() ? DEFAULT_REFUSAL_TEXT : text;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private boolean isCanceled(Long runId, AtomicBoolean cancelFlag) {
        if (cancelFlag.get()) {
            return true;
        }
        EvalRun current = runMapper.selectById(runId);
        return current == null || "CANCELED".equals(current.getState());    }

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

    /** 题型分组的 key：未分类统一归入 UNCLASSIFIED，避免前端出现空白分组。 */
    private static String caseTypeKey(String caseType) {
        return caseType == null || caseType.isBlank() ? "UNCLASSIFIED" : caseType;
    }

    private String errorMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName()
                : e.getMessage();
    }
}
