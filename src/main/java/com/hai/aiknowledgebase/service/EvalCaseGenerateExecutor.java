package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    /** 取样计划：把文档展开成待处理的片段列表（供提交前校验与执行复用）。 */
    public record Plan(List<WorkItem> items, int totalDocs, int skippedDocs) {
    }

    /** 单个待生成片段。 */
    public record WorkItem(Long documentId, KnowledgeDocumentChunk chunk) {
    }

    /**
     * 生成取样计划：文档 → 均匀取样片段。
     *
     * @param kbId        文档所属知识库
     * @param documentIds 指定文档；为空则用该 KB 下全部已切片文档
     * @param chunksPerDoc 每个文档取样片段数
     */
    public Plan plan(Long kbId, List<Long> documentIds, int chunksPerDoc) {
        List<KnowledgeDocument> docs;
        if (documentIds == null || documentIds.isEmpty()) {
            docs = documentMapper.selectList(new LambdaQueryWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getKbId, kbId)
                    .eq(KnowledgeDocument::getIsDeleted, 0)
                    .orderByDesc(KnowledgeDocument::getId));
        } else {
            docs = documentMapper.selectBatchIds(documentIds);
            docs.removeIf(d -> !Objects.equals(d.getKbId(), kbId)
                    || (d.getIsDeleted() != null && d.getIsDeleted() == 1));
            if (docs.isEmpty()) {
                throw new BusinessException(400, "指定的文档不属于该评测集知识库或已删除");
            }
        }

        List<WorkItem> items = new ArrayList<>();
        int skippedDocs = 0;
        for (KnowledgeDocument doc : docs) {
            List<KnowledgeDocumentChunk> allChunks = chunkMapper.selectList(
                    new LambdaQueryWrapper<KnowledgeDocumentChunk>()
                            .eq(KnowledgeDocumentChunk::getDocumentId, doc.getId())
                            .eq(KnowledgeDocumentChunk::getEnabled, true)
                            .orderByAsc(KnowledgeDocumentChunk::getChunkIndex));
            if (allChunks.isEmpty()) {
                skippedDocs++;
                continue;
            }
            for (KnowledgeDocumentChunk chunk : sampleChunks(allChunks, chunksPerDoc)) {
                items.add(new WorkItem(doc.getId(), chunk));
            }
        }
        return new Plan(items, docs.size(), skippedDocs);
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
            int perChunk = task.getQuestionsPerChunk() == null ? 2 : task.getQuestionsPerChunk();
            Plan plan = plan(dataset.getKbId(), task.getDocumentIds(), perDoc);

            int generated = 0;
            int skippedChunks = 0;
            int processed = 0;
            List<WorkItem> items = plan.items();

            // 分批并行：每批最多 LLM_PARALLELISM 个调用，批内并行、批间顺序落库，
            // 既压缩总耗时，又保证 Case 落库顺序与取样顺序一致
            for (int start = 0; start < items.size(); start += LLM_PARALLELISM) {
                if (isCanceled(taskId, cancelFlag)) {
                    break;
                }
                int end = Math.min(start + LLM_PARALLELISM, items.size());
                List<CompletableFuture<List<String>>> batch = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    WorkItem item = items.get(i);
                    batch.add(CompletableFuture.supplyAsync(() -> caseGenerator.generateQuestions(
                            item.chunk(), perChunk, dataset.getKbId(), String.valueOf(task.getDatasetId())),
                            llmExecutor));
                }
                for (int i = start; i < end; i++) {
                    List<String> questions;
                    try {
                        questions = batch.get(i - start).join();
                    } catch (Exception e) {
                        log.warn("生成问答对失败: taskId={}, chunkId={}, error={}",
                                taskId, items.get(i).chunk().getId(), e.getMessage());
                        questions = List.of();
                    }
                    processed++;
                    if (questions.isEmpty()) {
                        skippedChunks++;
                    } else {
                        WorkItem item = items.get(i);
                        for (String q : questions) {
                            caseMapper.insert(EvalCase.builder()
                                    .datasetId(task.getDatasetId())
                                    .query(q)
                                    .relevantDocumentIds(List.of(item.documentId()))
                                    .relevantChunkIds(List.of(item.chunk().getId()))
                                    .tags(List.of("auto-generated"))
                                    .sortOrder(0)
                                    .createdAt(LocalDateTime.now())
                                    .isDeleted(0)
                                    .build());
                            generated++;
                        }
                    }
                    updateProgress(taskId, processed, generated, skippedChunks);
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
            finished.setFinishedAt(LocalDateTime.now());
            if (canceled) {
                taskMapper.updateById(finished);
            } else {
                taskMapper.update(finished, new LambdaUpdateWrapper<EvalGenerateTask>()
                        .eq(EvalGenerateTask::getId, taskId)
                        .ne(EvalGenerateTask::getState, "CANCELED"));
            }
            log.info("Case 自动生成完成: taskId={}, state={}, generated={}, processed={}/{}",
                    taskId, finished.getState(), generated, processed, items.size());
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

    private boolean isCanceled(Long taskId, AtomicBoolean cancelFlag) {
        if (cancelFlag.get()) {
            return true;
        }
        EvalGenerateTask current = taskMapper.selectById(taskId);
        return current == null || "CANCELED".equals(current.getState());
    }

    private void updateProgress(Long taskId, int processed, int generated, int skippedChunks) {
        EvalGenerateTask update = new EvalGenerateTask();
        update.setId(taskId);
        update.setProcessedChunks(processed);
        update.setGeneratedCount(generated);
        update.setSkippedChunks(skippedChunks);
        taskMapper.updateById(update);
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
