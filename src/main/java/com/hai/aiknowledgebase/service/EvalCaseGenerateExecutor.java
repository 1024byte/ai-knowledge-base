package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hai.aiknowledgebase.common.VectorStatus;
import com.hai.aiknowledgebase.dto.eval.EvalSkippedChunk;
import com.hai.aiknowledgebase.entity.EvalCase;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalGenerateTask;
import com.hai.aiknowledgebase.entity.KnowledgeDocument;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalGenerateTaskMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentChunkMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 后台执行评测 Case 自动生成任务。
 *
 * <p>改造要点：生成过程不再占用单次 HTTP 请求，接口提交后立即返回 taskId，
 * 本执行器串行推进任务、并行调用 LLM（{@link #LLM_PARALLELISM}），
 * 每处理完一个片段即落库并更新进度，前端轮询即可看到进展。</p>
 */
@Slf4j
@Service
public class EvalCaseGenerateExecutor {

    /** 单次任务最多处理的片段数：控制整体耗时与 LLM 调用成本 */
    public static final int MAX_TOTAL_CHUNKS = 40;

    /** 题型常量：自动生成的 Case 统一记为事实型 */
    public static final String TYPE_FACT = "fact";

    /** 单个片段最多生成的问题数 */
    private static final int MAX_CASES_PER_CHUNK = 3;

    /** 并行调用 LLM 的并发度：兼顾速度与本地模型压力 */
    private static final int LLM_PARALLELISM = 3;

    private final EvalGenerateTaskMapper taskMapper;
    private final EvalCaseMapper caseMapper;
    private final EvalDatasetMapper datasetMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentChunkMapper chunkMapper;
    private final EvalCaseGenerator caseGenerator;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final ThreadPoolTaskExecutor llmExecutor;

    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    public EvalCaseGenerateExecutor(EvalGenerateTaskMapper taskMapper,
                                    EvalCaseMapper caseMapper,
                                    EvalDatasetMapper datasetMapper,
                                    KnowledgeDocumentMapper documentMapper,
                                    KnowledgeDocumentChunkMapper chunkMapper,
                                    EvalCaseGenerator caseGenerator,
                                    @Qualifier("evalGenTaskExecutor") ThreadPoolTaskExecutor taskExecutor,
                                    @Qualifier("evalGenLlmExecutor") ThreadPoolTaskExecutor llmExecutor) {
        this.taskMapper = taskMapper;
        this.caseMapper = caseMapper;
        this.datasetMapper = datasetMapper;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.caseGenerator = caseGenerator;
        this.taskExecutor = taskExecutor;
        this.llmExecutor = llmExecutor;
    }

    public void submit(Long taskId) {
        taskExecutor.execute(() -> execute(taskId));
    }

    public void requestCancel(Long taskId) {
        cancelFlags.computeIfAbsent(taskId, ignored -> new AtomicBoolean()).set(true);
    }

    /**
     * 取样计划：把文档展开成待处理的片段列表（供提交前校验与执行复用）。
     *
     * @param items          本轮待生成片段
     * @param totalDocs      参与取样（含被跳过）的文档数
     * @param skippedDocs    没有可用片段而被跳过的文档数
     * @param excludedChunks 因已在该评测集现有 Case 中出过题而被排除的片段数
     * @param expectedChunks 不考虑排除时本应取样的片段数，用于提示「剩余不足」
     */
    public record Plan(List<WorkItem> items, int totalDocs, int skippedDocs,
                       int excludedChunks, int expectedChunks) {
    }

    /** 单个待生成片段。 */
    public record WorkItem(Long documentId, String documentName, KnowledgeDocumentChunk chunk) {
    }

    /** 生成计划快照中的答案策略（来自 eval_generate_task.plan_config）。 */
    private record AnswerPolicy(String mode, double ratio) {
    }

    /**
     * 生成取样计划：文档 → 均匀取样片段。
     *
     * <p>已在该评测集现有 Case 中作为证据出现过的片段会被排除，因此重复提交本任务
     * 是在「还没出过题」的片段上继续补充，而不是对同一片段重复出题。
     * 排除后仍按均匀步长取样，保证继续覆盖文档剩余部分。</p>
     *
     * @param kbId         文档所属知识库
     * @param datasetId    目标评测集，用于读取已出过题的片段
     * @param documentIds  指定文档；为空则用该 KB 下全部已切片文档
     * @param chunksPerDoc 每个文档取样片段数
     */
    public Plan plan(Long kbId, Long datasetId, List<Long> documentIds, int chunksPerDoc) {
        List<KnowledgeDocument> docs;
        if (documentIds == null || documentIds.isEmpty()) {
            docs = documentMapper.selectList(new LambdaQueryWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getKbId, kbId)
                    .orderByDesc(KnowledgeDocument::getId));
        } else {
            docs = documentMapper.selectBatchIds(documentIds);
            docs.removeIf(d -> !Objects.equals(d.getKbId(), kbId));
            if (docs.isEmpty()) {
                throw new BusinessException(400, "指定的文档不属于该评测集知识库");
            }
        }

        Set<Long> covered = coveredChunkIds(datasetId);
        List<WorkItem> items = new ArrayList<>();
        int skippedDocs = 0;
        int excludedChunks = 0;
        int expectedChunks = 0;
        for (KnowledgeDocument doc : docs) {
            List<KnowledgeDocumentChunk> allChunks = chunkMapper.selectList(
                    new LambdaQueryWrapper<KnowledgeDocumentChunk>()
                            .eq(KnowledgeDocumentChunk::getDocumentId, doc.getId())
                            .eq(KnowledgeDocumentChunk::getEnabled, true)
                            // 只取已向量化完成的切片：未完成的切片检索不到，生成的题必然未命中
                            .eq(KnowledgeDocumentChunk::getVectorStatus, VectorStatus.CHUNK_COMPLETED)
                            .orderByAsc(KnowledgeDocumentChunk::getChunkIndex));
            if (allChunks.isEmpty()) {
                skippedDocs++;
                continue;
            }
            expectedChunks += Math.min(allChunks.size(), chunksPerDoc);
            int before = allChunks.size();
            allChunks.removeIf(chunk -> covered.contains(chunk.getId()));
            excludedChunks += before - allChunks.size();
            if (allChunks.isEmpty()) {
                // 该文档的可用片段全部出过题，等同于无可取样内容
                skippedDocs++;
                continue;
            }
            for (KnowledgeDocumentChunk chunk : sampleChunks(allChunks, chunksPerDoc)) {
                items.add(new WorkItem(doc.getId(), documentName(doc), chunk));
            }
        }
        return new Plan(items, docs.size(), skippedDocs, excludedChunks, expectedChunks);
    }

    /** 该评测集现有 Case 已作为证据片段使用的 ID 集合。 */
    private Set<Long> coveredChunkIds(Long datasetId) {
        if (datasetId == null) {
            return Set.of();
        }
        List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .select(EvalCase::getRelevantChunkIds)
                .eq(EvalCase::getDatasetId, datasetId)
                .eq(EvalCase::getIsDeleted, 0));
        Set<Long> ids = new HashSet<>();
        for (EvalCase evalCase : cases) {
            if (evalCase.getRelevantChunkIds() != null) {
                ids.addAll(evalCase.getRelevantChunkIds());
            }
        }
        return ids;
    }

    /** 文档展示名：优先标题，缺失时退回文件名。 */
    private String documentName(KnowledgeDocument doc) {
        if (doc.getTitle() != null && !doc.getTitle().isBlank()) {
            return doc.getTitle().trim();
        }
        return doc.getFileName() == null ? ("文档#" + doc.getId()) : doc.getFileName();
    }

    /** 自动生成的 Case 统一带 auto-generated 标签；题型写入独立字段 caseType。 */
    private List<String> buildTags() {
        List<String> tags = new ArrayList<>(1);
        tags.add("auto-generated");
        return tags;
    }

    /** 从全量 chunk 中均匀取样，保证覆盖文档各部分。 */
    private List<KnowledgeDocumentChunk> sampleChunks(List<KnowledgeDocumentChunk> chunks, int count) {
        if (chunks.size() <= count) {
            return chunks;
        }
        if (count <= 1) {
            // 只取 1 个时无法做等步长插值，取首尾之间位置的片段即可，避免除零
            return List.of(chunks.get(0));
        }
        List<KnowledgeDocumentChunk> result = new ArrayList<>();
        int step = (chunks.size() - 1) / (count - 1);
        for (int i = 0; i < count; i++) {
            result.add(chunks.get(i * step));
        }
        // 保证最后一个也被覆盖
        if (result.get(result.size() - 1) != chunks.get(chunks.size() - 1)) {
            result.set(result.size() - 1, chunks.get(chunks.size() - 1));
        }
        return result;
    }

    /** 供线程池任务及单元测试直接调用。 */
    public void execute(Long taskId) {
        AtomicBoolean cancelFlag = cancelFlags.computeIfAbsent(taskId, ignored -> new AtomicBoolean());
        try {
            EvalGenerateTask task = taskMapper.selectById(taskId);
            if (task == null || "CANCELED".equals(task.getState())) {
                return;
            }
            if (!"PENDING".equals(task.getState()) && !"RUNNING".equals(task.getState())) {
                return;
            }
            if ("PENDING".equals(task.getState())) {
                EvalGenerateTask running = new EvalGenerateTask();
                running.setId(taskId);
                running.setState("RUNNING");
                running.setStartedAt(LocalDateTime.now());
                int updated = taskMapper.update(running, new LambdaUpdateWrapper<EvalGenerateTask>()
                        .eq(EvalGenerateTask::getId, taskId)
                        .eq(EvalGenerateTask::getState, "PENDING"));
                if (updated == 0) {
                    return;
                }
            }

            EvalDataset dataset = datasetMapper.selectById(task.getDatasetId());
            if (dataset == null) {
                throw new BusinessException(400, "评测集不存在");
            }
            int perDoc = task.getChunksPerDoc() == null ? 5 : task.getChunksPerDoc();
            int perChunk = Math.max(1, Math.min(MAX_CASES_PER_CHUNK,
                    task.getQuestionsPerChunk() == null ? 2 : task.getQuestionsPerChunk()));
            Plan plan = plan(dataset.getKbId(), task.getDatasetId(), task.getDocumentIds(), perDoc);
            List<WorkItem> items = plan.items();

            AnswerPolicy answerPolicy = answerPolicyOf(task.getPlanConfig());

            // 取样计划即最终处理量，先同步总数，避免进度条失真
            EvalGenerateTask totalUpdate = new EvalGenerateTask();
            totalUpdate.setId(taskId);
            totalUpdate.setTotalChunks(items.size());
            taskMapper.updateById(totalUpdate);

            int generated = 0;
            int skippedChunks = 0;
            int filteredCases = 0;
            int processed = 0;
            List<EvalSkippedChunk> skippedDetail = new ArrayList<>();

            // 分批并行：每批最多 LLM_PARALLELISM 个调用，批内并行、批间顺序落库，
            // 既压缩总耗时，又保证 Case 落库顺序与取样顺序一致
            for (int start = 0; start < items.size(); start += LLM_PARALLELISM) {
                if (isCanceled(taskId, cancelFlag)) {
                    break;
                }
                int end = Math.min(start + LLM_PARALLELISM, items.size());
                List<CompletableFuture<List<EvalCaseGenerator.GeneratedCase>>> batch = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    WorkItem work = items.get(i);
                    batch.add(CompletableFuture.supplyAsync(() -> caseGenerator.generateCases(
                            work.chunk(), perChunk, dataset.getKbId(),
                            String.valueOf(task.getDatasetId())),
                            llmExecutor));
                }
                for (int i = start; i < end; i++) {
                    List<EvalCaseGenerator.GeneratedCase> cases;
                    String failure = null;
                    try {
                        cases = batch.get(i - start).join();
                    } catch (Exception e) {
                        failure = errorMessage(e);
                        log.warn("生成问答对失败: taskId={}, chunkId={}, error={}",
                                taskId, items.get(i).chunk().getId(), failure);
                        cases = List.of();
                    }
                    processed++;
                    WorkItem item = items.get(i);
                    int inserted = 0;
                    List<String> rejectReasons = new ArrayList<>();
                    for (EvalCaseGenerator.GeneratedCase candidate : cases) {
                        // 关键词泄露质检：问题照抄原文会被 BM25 直接命中，导致检索指标虚高
                        EvalCaseQualityChecker.Result quality =
                                EvalCaseQualityChecker.check(candidate.question(), item.chunk().getText());
                        if (quality.rejected()) {
                            filteredCases++;
                            rejectReasons.add(quality.reason());
                            log.info("Case 质检未通过已丢弃: chunkId={}, question={}, reason={}",
                                    item.chunk().getId(), candidate.question(), quality.reason());
                            continue;
                        }
                        String answer = keepAnswer(answerPolicy, candidate.question())
                                ? candidate.answer() : null;
                        caseMapper.insert(EvalCase.builder()
                                .datasetId(task.getDatasetId())
                                .query(candidate.question())
                                .relevantDocumentIds(List.of(item.documentId()))
                                .relevantChunkIds(List.of(item.chunk().getId()))
                                .referenceAnswer(answer)
                                .caseType(TYPE_FACT)
                                .reviewed(false)
                                .tags(buildTags())
                                .sortOrder(0)
                                .createdAt(LocalDateTime.now())
                                .isDeleted(0)
                                .build());
                        inserted++;
                        generated++;
                    }
                    if (inserted == 0) {
                        skippedChunks++;
                        skippedDetail.add(buildSkippedDetail(item, failure, cases.isEmpty(), rejectReasons));
                    }
                    updateProgress(taskId, processed, generated, skippedChunks, skippedDetail);
                }
            }

            refreshCaseCount(task.getDatasetId());

            boolean canceled = isCanceled(taskId, cancelFlag);
            EvalGenerateTask finished = new EvalGenerateTask();
            finished.setId(taskId);
            finished.setState(canceled ? "CANCELED" : "SUCCESS");
            finished.setProcessedChunks(processed);
            finished.setGeneratedCount(generated);
            finished.setSkippedChunks(skippedChunks);
            finished.setTotalDocs(plan.totalDocs());
            finished.setSkippedDocs(plan.skippedDocs());
            finished.setSkippedDetail(skippedDetail);
            finished.setFinishedAt(LocalDateTime.now());
            if (canceled) {
                taskMapper.updateById(finished);
            } else {
                taskMapper.update(finished, new LambdaUpdateWrapper<EvalGenerateTask>()
                        .eq(EvalGenerateTask::getId, taskId)
                        .ne(EvalGenerateTask::getState, "CANCELED"));
            }
            log.info("Case 自动生成完成: taskId={}, state={}, generated={}, filtered={}, processed={}/{}",
                    taskId, finished.getState(), generated, filteredCases, processed, items.size());
        } catch (Exception e) {
            log.error("Case 自动生成失败: taskId={}", taskId, e);
            EvalGenerateTask failed = new EvalGenerateTask();
            failed.setId(taskId);
            failed.setState("FAILED");
            failed.setErrorMessage(errorMessage(e));
            failed.setFinishedAt(LocalDateTime.now());
            taskMapper.update(failed, new LambdaUpdateWrapper<EvalGenerateTask>()
                    .eq(EvalGenerateTask::getId, taskId)
                    .ne(EvalGenerateTask::getState, "CANCELED"));
        } finally {
            cancelFlags.remove(taskId);
        }
    }

    /** 读取生成计划快照中的答案策略；未配置时默认全部保留标准答案。 */
    @SuppressWarnings("unchecked")
    private AnswerPolicy answerPolicyOf(Map<String, Object> planConfig) {
        if (planConfig == null || planConfig.isEmpty()) {
            return new AnswerPolicy("ALL", 1.0);
        }
        Map<String, Object> policy = planConfig.get("answerPolicy") instanceof Map<?, ?>
                ? (Map<String, Object>) planConfig.get("answerPolicy") : Map.of();
        String mode = policy.get("mode") == null ? "ALL" : String.valueOf(policy.get("mode"));
        double ratio = policy.get("ratio") instanceof Number number ? number.doubleValue() : 1.0;
        return new AnswerPolicy(mode, ratio);
    }

    /** 答案策略：ALL 全保留；NONE 全部置空；RATIO 用问题哈希保证同配置可复现。 */
    private boolean keepAnswer(AnswerPolicy policy, String question) {
        if ("NONE".equalsIgnoreCase(policy.mode())) {
            return false;
        }
        if (!"RATIO".equalsIgnoreCase(policy.mode())) {
            return true;
        }
        int threshold = (int) Math.round(Math.max(0, Math.min(1, policy.ratio())) * 100);
        return Math.floorMod(Objects.hashCode(question), 100) < threshold;
    }

    private boolean isCanceled(Long taskId, AtomicBoolean cancelFlag) {
        if (cancelFlag.get()) {
            return true;
        }
        EvalGenerateTask current = taskMapper.selectById(taskId);
        return current == null || "CANCELED".equals(current.getState());
    }

    private void updateProgress(Long taskId, int processed, int generated, int skippedChunks,
                                List<EvalSkippedChunk> skippedDetail) {
        EvalGenerateTask update = new EvalGenerateTask();
        update.setId(taskId);
        update.setProcessedChunks(processed);
        update.setGeneratedCount(generated);
        update.setSkippedChunks(skippedChunks);
        update.setSkippedDetail(skippedDetail);
        taskMapper.updateById(update);
    }

    /**
     * 构造「该片段被跳过」的说明，供前端弹窗展示。
     *
     * @param failure       LLM 调用异常信息；成功时为 null
     * @param emptyOutput   模型是否没有返回任何候选问题
     * @param rejectReasons 质检拦截原因列表
     */
    private EvalSkippedChunk buildSkippedDetail(WorkItem item, String failure,
                                                boolean emptyOutput, List<String> rejectReasons) {
        String reason;
        if (failure != null) {
            reason = "模型调用失败：" + truncate(failure, 120);
        } else if (emptyOutput) {
            reason = "模型未返回有效问题";
        } else if (!rejectReasons.isEmpty()) {
            reason = "生成的问题未通过质检：" + truncate(String.join("；", rejectReasons), 120);
        } else {
            reason = "未生成有效问题";
        }
        String text = item.chunk().getText() == null ? "" : item.chunk().getText().trim();
        return new EvalSkippedChunk(item.documentId(), item.documentName(),
                item.chunk().getId(), item.chunk().getChunkIndex(), reason, truncate(text, 80));
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength) + "…";
    }

    private void refreshCaseCount(Long datasetId) {
        Long count = caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, datasetId)
                .eq(EvalCase::getIsDeleted, 0));
        EvalDataset update = new EvalDataset();
        update.setId(datasetId);
        update.setCaseCount(count == null ? 0 : count.intValue());
        update.setUpdatedAt(LocalDateTime.now());
        datasetMapper.updateById(update);
    }

    private String errorMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName()
                : e.getMessage();
    }
}
