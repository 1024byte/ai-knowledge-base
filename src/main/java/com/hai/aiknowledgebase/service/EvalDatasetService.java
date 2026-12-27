package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalCaseRequest;
import com.hai.aiknowledgebase.dto.eval.EvalCaseVO;
import com.hai.aiknowledgebase.dto.eval.EvalDatasetVO;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalCase;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalGenerateTask;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.KnowledgeDocument;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalGenerateTaskMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentChunkMapper;
import com.hai.aiknowledgebase.dto.eval.EvalReferenceDraftRequest;
import com.hai.aiknowledgebase.dto.eval.EvalReferenceDraftVO;
import com.hai.aiknowledgebase.dto.eval.EvalQueryDraftRequest;
import com.hai.aiknowledgebase.dto.eval.EvalQueryDraftVO;
import dev.langchain4j.data.segment.TextSegment;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.mapper.handler.JsonbTypeHandler;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 评测集与 Case 管理。
 *
 * <p>权限：对所属知识库具备 VIEWER 即可创建与维护；删除评测集需创建人或 KB 管理员。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalDatasetService {

    private static final int MAX_IMPORT_CASES = 500;
    private static final long MAX_IMPORT_BYTES = 2L * 1024 * 1024;
    private static final int MAX_MESSAGE_ITEMS = 20;

    private final EvalDatasetMapper datasetMapper;
    private final EvalCaseMapper caseMapper;
    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalBaselineMapper baselineMapper;
    private final EvalGenerateTaskMapper generateTaskMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentChunkMapper chunkMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final UserMapper userMapper;
    private final KbPermissionService kbPermissionService;
    private final EvalCaseGenerateExecutor generateExecutor;
    private final EvalAnswerGenerator answerGenerator;
    private final EvalCaseGenerator caseGenerator;

    private final ObjectMapper objectMapper = JsonbTypeHandler.mapper();

    // ==================== 评测集 ====================

    public List<EvalDatasetVO> list(Long kbId, String keyword) {
        Long userId = SecurityUtils.getCurrentUserId();
        Set<Long> visibleKbIds = new LinkedHashSet<>(kbPermissionService.getVisibleKbIds(userId));

        LambdaQueryWrapper<EvalDataset> wrapper = new LambdaQueryWrapper<EvalDataset>()
                .eq(EvalDataset::getIsDeleted, 0)
                .orderByDesc(EvalDataset::getId);
        if (kbId != null) {
            checkKbVisible(visibleKbIds, kbId);
            wrapper.eq(EvalDataset::getKbId, kbId);
        } else if (!visibleKbIds.isEmpty()) {
            wrapper.in(EvalDataset::getKbId, visibleKbIds);
        } else {
            return List.of();
        }
        if (keyword != null && !keyword.isBlank()) {
            wrapper.like(EvalDataset::getName, keyword.trim());
        }

        List<EvalDataset> datasets = datasetMapper.selectList(wrapper);
        Map<Long, String> kbNames = kbNames(datasets.stream().map(EvalDataset::getKbId).collect(Collectors.toSet()));
        return datasets.stream().map(d -> {
            EvalRun lastRun = latestRun(d.getId());
            return toVO(d, kbNames.get(d.getKbId()), lastRun);
        }).collect(Collectors.toList());
    }

    public EvalDatasetVO.Detail detail(Long id) {
        EvalDataset dataset = requireDataset(id);
        EvalRun lastRun = latestRun(id);
        EvalDatasetVO.Detail detail = new EvalDatasetVO.Detail();
        EvalDatasetVO base = toVO(dataset, kbName(dataset.getKbId()), lastRun);
        detail.setId(base.getId());
        detail.setKbId(base.getKbId());
        detail.setKbName(base.getKbName());
        detail.setName(base.getName());
        detail.setDescription(base.getDescription());
        detail.setCaseCount(base.getCaseCount());
        detail.setReviewedCaseCount(base.getReviewedCaseCount());
        detail.setLastRunAt(base.getLastRunAt());
        detail.setLastRunState(base.getLastRunState());
        detail.setCreatedAt(base.getCreatedAt());
        detail.setUpdatedAt(base.getUpdatedAt());
        detail.setCases(listCaseVOs(id));
        return detail;
    }

    @Transactional
    public Long create(Long kbId, String name, String description) {
        if (kbId == null) {
            throw new BusinessException(400, "参数校验失败：kbId 不能为空");
        }
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "参数校验失败：name 不能为空");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), kbId, Role.VIEWER);
        EvalDataset dataset = EvalDataset.builder()
                .kbId(kbId)
                .name(name.trim())
                .description(description)
                .caseCount(0)
                .createdBy(SecurityUtils.getCurrentUserId())
                .createdByName(SecurityUtils.getCurrentUsername())
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .isDeleted(0)
                .build();
        datasetMapper.insert(dataset);
        return dataset.getId();
    }

    @Transactional
    public void update(Long id, String name, String description) {
        EvalDataset dataset = requireDataset(id);
        if (name != null) {
            if (name.isBlank()) {
                throw new BusinessException(400, "参数校验失败：name 不能为空");
            }
            dataset.setName(name.trim());
        }
        if (description != null) {
            dataset.setDescription(description);
        }
        dataset.setUpdatedAt(LocalDateTime.now());
        datasetMapper.updateById(dataset);
    }

    @Transactional
    public void delete(Long id) {
        EvalDataset dataset = requireDataset(id);
        checkManagePermission(dataset);
        Long runCount = runMapper.selectCount(new LambdaQueryWrapper<EvalRun>().eq(EvalRun::getDatasetId, id));
        if (runCount != null && runCount > 0) {
            throw new BusinessException(400, "该评测集存在运行记录，无法删除");
        }
        dataset.setIsDeleted(1);
        dataset.setUpdatedAt(LocalDateTime.now());
        datasetMapper.updateById(dataset);
    }

    /**
     * 物理清理指定知识库下的全部评测数据（知识库删除时级联调用）。
     *
     * <p>评测各表之间只有逻辑关联、没有外键，因此按「运行 Case → 基线 → 运行记录 →
     * Case → 生成任务 → 评测集」的顺序逐表物理删除，避免留下指向已删除知识库的孤儿数据。</p>
     *
     * @param kbId 知识库 ID
     */
    @Transactional
    public void purgeByKbId(Long kbId) {
        List<Long> datasetIds = datasetMapper.selectList(new LambdaQueryWrapper<EvalDataset>()
                        .eq(EvalDataset::getKbId, kbId))
                .stream().map(EvalDataset::getId).collect(Collectors.toList());
        List<Long> runIds = runMapper.selectList(new LambdaQueryWrapper<EvalRun>()
                        .eq(EvalRun::getKbId, kbId))
                .stream().map(EvalRun::getId).collect(Collectors.toList());

        if (!runIds.isEmpty()) {
            runCaseMapper.delete(new LambdaQueryWrapper<EvalRunCase>()
                    .in(EvalRunCase::getRunId, runIds));
        }
        if (!datasetIds.isEmpty()) {
            baselineMapper.delete(new LambdaQueryWrapper<EvalBaseline>()
                    .in(EvalBaseline::getDatasetId, datasetIds));
            generateTaskMapper.delete(new LambdaQueryWrapper<EvalGenerateTask>()
                    .in(EvalGenerateTask::getDatasetId, datasetIds));
            caseMapper.delete(new LambdaQueryWrapper<EvalCase>()
                    .in(EvalCase::getDatasetId, datasetIds));
            datasetMapper.deleteBatchIds(datasetIds);
        }
        if (!runIds.isEmpty()) {
            runMapper.deleteBatchIds(runIds);
        }
        log.info("已物理清理知识库评测数据: kbId={}, datasetCount={}, runCount={}",
                kbId, datasetIds.size(), runIds.size());
    }

    // ==================== Case ====================

    public List<EvalCaseVO> listCaseVOs(Long datasetId) {
        List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, datasetId)
                .eq(EvalCase::getIsDeleted, 0)
                .orderByAsc(EvalCase::getSortOrder)
                .orderByAsc(EvalCase::getId));
        Set<Long> docIds = cases.stream()
                .filter(c -> c.getRelevantDocumentIds() != null)
                .flatMap(c -> c.getRelevantDocumentIds().stream())
                .collect(Collectors.toSet());
        Map<Long, KnowledgeDocument> docs = documents(docIds);
        return cases.stream().map(c -> toCaseVO(c, docs)).collect(Collectors.toList());
    }

    @Transactional
    public Long addCase(Long datasetId, EvalCaseRequest request) {
        EvalDataset dataset = requireDataset(datasetId);
        List<String> tags = request.getTags() == null ? List.of() : request.getTags();
        validateCase(dataset, request.getQuery(), request.getRelevantDocumentIds(), tags);
        validateChunkIds(request.getRelevantDocumentIds(), request.getRelevantChunkIds());
        EvalCase evalCase = EvalCase.builder()
                .datasetId(datasetId)
                .query(request.getQuery().trim())
                .relevantDocumentIds(request.getRelevantDocumentIds())
                .relevantChunkIds(normalizeIds(request.getRelevantChunkIds()))
                .referenceAnswer(request.getReferenceAnswer())
                .caseType(normalizeCaseType(request.getCaseType()))
                .reviewed(true)
                .tags(tags)
                .sortOrder(request.getSortOrder() == null ? 0 : request.getSortOrder())
                .createdAt(LocalDateTime.now())
                .isDeleted(0)
                .build();
        caseMapper.insert(evalCase);
        refreshCaseCount(datasetId);
        return evalCase.getId();
    }

    @Transactional
    public Map<String, Object> addCasesBatch(Long datasetId, List<EvalCaseRequest> requests) {
        EvalDataset dataset = requireDataset(datasetId);
        if (requests == null || requests.isEmpty()) {
            throw new BusinessException(400, "参数校验失败：cases 不能为空");
        }
        int imported = 0;
        int failed = 0;
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            EvalCaseRequest request = requests.get(i);
            try {
                List<String> tags = request.getTags() == null ? List.of() : request.getTags();
                validateCase(dataset, request.getQuery(), request.getRelevantDocumentIds(), tags);
                validateChunkIds(request.getRelevantDocumentIds(), request.getRelevantChunkIds());
                caseMapper.insert(EvalCase.builder()
                        .datasetId(datasetId)
                        .query(request.getQuery().trim())
                        .relevantDocumentIds(request.getRelevantDocumentIds())
                        .relevantChunkIds(normalizeIds(request.getRelevantChunkIds()))
                        .referenceAnswer(request.getReferenceAnswer())
                        .caseType(normalizeCaseType(request.getCaseType()))
                        .reviewed(true)
                        .tags(tags)
                        .sortOrder(request.getSortOrder() == null ? 0 : request.getSortOrder())
                        .createdAt(LocalDateTime.now())
                        .isDeleted(0)
                        .build());
                imported++;
            } catch (BusinessException e) {
                failed++;
                if (problems.size() < MAX_MESSAGE_ITEMS) {
                    problems.add("第 " + (i + 1) + " 条: " + e.getMessage());
                }
            }
        }
        refreshCaseCount(datasetId);
        Map<String, Object> result = new HashMap<>();
        result.put("imported", imported);
        result.put("failed", failed);
        result.put("message", String.join("; ", problems));
        return result;
    }

    @Transactional
    public void updateCase(Long datasetId, Long caseId, EvalCaseRequest request) {
        EvalDataset dataset = requireDataset(datasetId);
        EvalCase evalCase = requireCase(datasetId, caseId);
        if (request.getQuery() != null) {
            if (request.getQuery().isBlank()) {
                throw new BusinessException(400, "参数校验失败：query 不能为空");
            }
            evalCase.setQuery(request.getQuery().trim());
        }
        if (request.getRelevantDocumentIds() != null) {
            List<String> tags = request.getTags() != null ? request.getTags() : evalCase.getTags();
            validateCase(dataset, evalCase.getQuery(), request.getRelevantDocumentIds(), tags);
            evalCase.setRelevantDocumentIds(request.getRelevantDocumentIds());
        }
        if (request.getRelevantChunkIds() != null) {
            validateChunkIds(evalCase.getRelevantDocumentIds(), request.getRelevantChunkIds());
            evalCase.setRelevantChunkIds(normalizeIds(request.getRelevantChunkIds()));
        }
        if (request.getReferenceAnswer() != null) {
            evalCase.setReferenceAnswer(request.getReferenceAnswer());
        }
        if (request.getCaseType() != null) {
            String caseType = normalizeCaseType(request.getCaseType());
            evalCase.setCaseType(caseType);
            if (caseType == null) {
                // MyBatis-Plus 默认忽略 null 字段，清空题型需要显式 SET NULL
                caseMapper.update(null, new LambdaUpdateWrapper<EvalCase>()
                        .eq(EvalCase::getId, evalCase.getId())
                        .set(EvalCase::getCaseType, null));
            }
        }
        if (request.getTags() != null) {
            evalCase.setTags(request.getTags());
        }
        if (request.getSortOrder() != null) {
            evalCase.setSortOrder(request.getSortOrder());
        }
        caseMapper.updateById(evalCase);
    }

    @Transactional
    public void deleteCase(Long datasetId, Long caseId) {
        requireDataset(datasetId);
        EvalCase evalCase = requireCase(datasetId, caseId);
        evalCase.setIsDeleted(1);
        caseMapper.updateById(evalCase);
        refreshCaseCount(datasetId);
    }

    /**
     * 批量确认 Case：自动生成的 Case 默认为待确认，确认后才参与正式跑批。
     *
     * @return 实际更新的条数（不存在或已删除的 id 会被忽略）
     */
    @Transactional
    public int reviewCases(Long datasetId, List<Long> caseIds) {
        requireDataset(datasetId);
        if (caseIds == null || caseIds.isEmpty()) {
            throw new BusinessException(400, "参数校验失败：caseIds 不能为空");
        }
        return caseMapper.update(null, new LambdaUpdateWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, datasetId)
                .in(EvalCase::getId, caseIds)
                .eq(EvalCase::getIsDeleted, 0)
                .set(EvalCase::getReviewed, true));
    }

    // ==================== 导入导出 ====================

    /**
     * 导入 JSON 文件。
     *
     * <p>支持两种标注方式：{@code relevant_document_ids}（文档主键，导出格式）与
     * {@code relevant_sources}（文件名，按 knowledge_document.file_name 在该 KB 内精确匹配，
     * 同名多条全部关联并记 warning）。两种方式最终关联为空都计 failed。</p>
     */
    @Transactional
    public Map<String, Object> importCases(Long datasetId, MultipartFile file) {
        EvalDataset dataset = requireDataset(datasetId);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "参数校验失败：file 不能为空");
        }
        if (file.getSize() > MAX_IMPORT_BYTES) {
            throw new BusinessException(400, "参数校验失败：文件不能超过 2MB");
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(file.getInputStream());
        } catch (IOException e) {
            throw new BusinessException(400, "参数校验失败：JSON 解析失败 - " + e.getMessage());
        }
        if (root == null || !root.isArray()) {
            throw new BusinessException(400, "参数校验失败：导入文件必须是 JSON 数组");
        }
        if (root.size() > MAX_IMPORT_CASES) {
            throw new BusinessException(400, "参数校验失败：单批最多 " + MAX_IMPORT_CASES + " 条");
        }

        int imported = 0;
        int failed = 0;
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < root.size(); i++) {
            JsonNode node = root.get(i);
            String query = node.path("query").asText(null);
            try {
                List<Long> chunkIds = readLongList(node.path("relevant_chunk_ids"));
                List<Long> docIds = resolveDocumentIds(dataset, node, problems);
                // 只给了证据切片时，自动反推所属文档，避免多跳/对比型导入必须手写文档 ID
                if (docIds.isEmpty() && !chunkIds.isEmpty()) {
                    docIds = deriveDocumentIdsFromChunks(chunkIds);
                }
                List<String> tags = readStringList(node.path("tags"));
                String caseType = normalizeCaseType(node.path("case_type").asText(null));
                validateCase(dataset, query, docIds, tags);
                validateChunkIds(docIds, chunkIds);
                caseMapper.insert(EvalCase.builder()
                        .datasetId(datasetId)
                        .query(query.trim())
                        .relevantDocumentIds(docIds)
                        .relevantChunkIds(normalizeIds(chunkIds))
                        .referenceAnswer(node.path("reference_answer").asText(null))
                        .caseType(caseType)
                        .reviewed(!node.has("reviewed") || node.path("reviewed").asBoolean(true))
                        .tags(tags)
                        .sortOrder(node.path("sort_order").asInt(0))
                        .createdAt(LocalDateTime.now())
                        .isDeleted(0)
                        .build());
                imported++;
            } catch (BusinessException e) {
                failed++;
                addProblem(problems, "第 " + (i + 1) + " 条: " + e.getMessage());
            }
        }
        refreshCaseCount(datasetId);

        Map<String, Object> result = new HashMap<>();
        result.put("imported", imported);
        result.put("failed", failed);
        result.put("message", String.join("; ", problems));
        log.info("评测集导入完成: datasetId={}, imported={}, failed={}", datasetId, imported, failed);
        return result;
    }

    /** 导出为与导入兼容的 JSON 数组字符串。 */
    public String exportDataset(Long datasetId) {
        requireDataset(datasetId);
        List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, datasetId)
                .eq(EvalCase::getIsDeleted, 0)
                .orderByAsc(EvalCase::getSortOrder)
                .orderByAsc(EvalCase::getId));
        Set<Long> docIds = cases.stream()
                .filter(c -> c.getRelevantDocumentIds() != null)
                .flatMap(c -> c.getRelevantDocumentIds().stream())
                .collect(Collectors.toSet());
        Map<Long, KnowledgeDocument> docs = documents(docIds);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (EvalCase c : cases) {
            Map<String, Object> row = new HashMap<>();
            row.put("query", c.getQuery());
            row.put("relevant_document_ids", c.getRelevantDocumentIds());
            row.put("relevant_chunk_ids", c.getRelevantChunkIds() == null ? List.of() : c.getRelevantChunkIds());
            row.put("relevant_sources", c.getRelevantDocumentIds() == null ? List.of()
                    : c.getRelevantDocumentIds().stream()
                            .map(docs::get)
                            .filter(Objects::nonNull)
                            .map(KnowledgeDocument::getFileName)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toList()));
            row.put("tags", c.getTags() == null ? List.of() : c.getTags());
            row.put("case_type", c.getCaseType());
            row.put("reviewed", c.getReviewed());
            row.put("reference_answer", c.getReferenceAnswer());
            row.put("sort_order", c.getSortOrder());
            rows.add(row);
        }
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rows);
        } catch (IOException e) {
            throw new BusinessException(500, "导出失败: " + e.getMessage());
        }
    }

    // ==================== 自动生成 Case（后台异步） ====================

    /**
     * 提交 Case 自动生成任务，立即返回 taskId，由后台线程池执行。
     *
     * <p>改为异步的原因：生成过程需要「文档数 × 每文档取样」次 LLM 调用，
     * 同步执行会远超 HTTP 请求超时（前端 30s），因此这里只做参数校验与任务落库，
     * 真正的生成与进度推进交给 {@link EvalCaseGenerateExecutor}，前端轮询任务接口。</p>
     *
     * @param datasetId         目标评测集（必须与文档归属同一知识库）
     * @param documentIds       指定文档；空则用该 KB 下所有已切片文档
     * @param chunksPerDoc      每个文档取多少个 chunk（默认 5）
     * @param questionsPerChunk 每个 chunk 最多生成几条问题（1~3，默认 2）
     * @param answerMode        标准答案策略：ALL / RATIO / NONE
     * @param answerRatio       RATIO 模式下的保留比例（0~1）
     * @return 任务 ID
     */
    public Map<String, Object> startGenerate(Long datasetId, List<Long> documentIds,
                                             Integer chunksPerDoc, Integer questionsPerChunk,
                                             String answerMode, Double answerRatio) {
        EvalDataset dataset = requireDataset(datasetId);

        int perDoc = chunksPerDoc == null ? 5 : Math.max(1, Math.min(20, chunksPerDoc));
        int perChunk = questionsPerChunk == null ? 2 : Math.max(1, Math.min(3, questionsPerChunk));
        Map<String, Object> planConfig = buildAnswerPolicyConfig(answerMode, answerRatio);

        Long active = generateTaskMapper.selectCount(new LambdaQueryWrapper<EvalGenerateTask>()
                .eq(EvalGenerateTask::getDatasetId, datasetId)
                .in(EvalGenerateTask::getState, "PENDING", "RUNNING"));
        if (active != null && active > 0) {
            throw new BusinessException(400, "该评测集已有生成任务进行中，请等待完成或取消后重试");
        }

        List<Long> docIds = documentIds == null ? List.of()
                : new ArrayList<>(new LinkedHashSet<>(documentIds));
        EvalCaseGenerateExecutor.Plan plan = generateExecutor.plan(dataset.getKbId(), datasetId, docIds, perDoc);
        if (plan.items().isEmpty()) {
            if (plan.excludedChunks() > 0) {
                throw new BusinessException(400, "所选文档的 " + plan.excludedChunks()
                        + " 个可用片段都已在现有 Case 中出过题，请更换文档或重新切片后再生成");
            }
            throw new BusinessException(400, "所选文档尚未切片，无法生成");
        }
        if (plan.items().size() > EvalCaseGenerateExecutor.MAX_TOTAL_CHUNKS) {
            throw new BusinessException(400, "单次最多处理 " + EvalCaseGenerateExecutor.MAX_TOTAL_CHUNKS
                    + " 个片段（当前 " + plan.items().size() + " 个），请减少文档数或每文档取样数");
        }

        EvalGenerateTask task = EvalGenerateTask.builder()
                .datasetId(datasetId)
                .state("PENDING")
                .documentIds(docIds)
                .chunksPerDoc(perDoc)
                .questionsPerChunk(perChunk)
                .planConfig(planConfig)
                .totalChunks(plan.items().size())
                .processedChunks(0)
                .generatedCount(0)
                .skippedChunks(0)
                .totalDocs(plan.totalDocs())
                .skippedDocs(plan.skippedDocs())
                .createdBy(SecurityUtils.getCurrentUserId())
                .createdAt(LocalDateTime.now())
                .build();
        try {
            generateTaskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(400, "该评测集已有生成任务进行中，请等待完成或取消后重试");
        }

        try {
            generateExecutor.submit(task.getId());
        } catch (TaskRejectedException e) {
            markGenerateTaskFailed(task.getId(), "生成任务提交被拒绝");
            throw new BusinessException(500, "生成任务提交失败，请稍后重试");
        }
        log.info("已提交 Case 生成任务: taskId={}, datasetId={}, chunks={}, 已出题跳过={}",
                task.getId(), datasetId, plan.items().size(), plan.excludedChunks());
        Map<String, Object> result = new HashMap<>();
        result.put("taskId", task.getId());
        if (plan.items().size() < plan.expectedChunks()) {
            // 剩余未出题片段不足：任务照常执行，但要明确告知本轮实际取样数
            result.put("notice", "已跳过 " + plan.excludedChunks() + " 个先前出过题的片段，本轮仅处理 "
                    + plan.items().size() + " 个片段（未出题片段已取样完）");
        }
        return result;
    }

    /**
     * 构建生成计划快照（仅承载答案策略）；不传答案策略时返回 null，执行器按全部保留处理。
     */
    private Map<String, Object> buildAnswerPolicyConfig(String answerMode, Double answerRatio) {
        if (answerMode == null && answerRatio == null) {
            return null;
        }
        String mode = answerMode == null ? "ALL" : answerMode.trim().toUpperCase(Locale.ROOT);
        if (!List.of("ALL", "RATIO", "NONE").contains(mode)) {
            throw new BusinessException(400, "标准答案策略只能是 ALL / RATIO / NONE");
        }
        double ratio = answerRatio == null ? 0.7 : answerRatio;
        if ("RATIO".equals(mode) && (ratio <= 0 || ratio > 1)) {
            throw new BusinessException(400, "答案保留比例需在 0~1 之间");
        }

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("answerPolicy", Map.of("mode", mode, "ratio", "RATIO".equals(mode) ? ratio : 1.0));
        return plan;
    }

    /** 查询生成任务进度（前端轮询）。 */    public Map<String, Object> generateTask(Long taskId) {
        EvalGenerateTask task = requireGenerateTask(taskId);
        requireDataset(task.getDatasetId());
        return toGenerateTaskVO(task);
    }

    /** 取消生成任务：已生成的 Case 保留，剩余片段不再处理。 */
    public void cancelGenerateTask(Long taskId) {
        EvalGenerateTask task = requireGenerateTask(taskId);
        requireDataset(task.getDatasetId());
        int updated = generateTaskMapper.update(null,
                new LambdaUpdateWrapper<EvalGenerateTask>()
                        .eq(EvalGenerateTask::getId, taskId)
                        .in(EvalGenerateTask::getState, "PENDING", "RUNNING")
                        .set(EvalGenerateTask::getState, "CANCELED")
                        .set(EvalGenerateTask::getFinishedAt, LocalDateTime.now()));
        if (updated == 0) {
            throw new BusinessException(400, "任务已结束，无法取消");
        }
        generateExecutor.requestCancel(taskId);
    }

    private EvalGenerateTask requireGenerateTask(Long taskId) {
        EvalGenerateTask task = taskId == null ? null : generateTaskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(400, "生成任务不存在");
        }
        return task;
    }

    private void markGenerateTaskFailed(Long taskId, String message) {
        EvalGenerateTask update = new EvalGenerateTask();
        update.setId(taskId);
        update.setState("FAILED");
        update.setErrorMessage(message);
        update.setFinishedAt(LocalDateTime.now());
        generateTaskMapper.updateById(update);
    }

    private Map<String, Object> toGenerateTaskVO(EvalGenerateTask task) {
        Map<String, Object> vo = new HashMap<>();
        vo.put("id", task.getId());
        vo.put("datasetId", task.getDatasetId());
        vo.put("state", task.getState());
        vo.put("totalChunks", task.getTotalChunks());
        vo.put("processedChunks", task.getProcessedChunks());
        vo.put("generatedCount", task.getGeneratedCount());
        vo.put("skippedChunks", task.getSkippedChunks());
        vo.put("totalDocs", task.getTotalDocs());
        vo.put("skippedDocs", task.getSkippedDocs());
        vo.put("skippedDetail", task.getSkippedDetail() == null ? List.of() : task.getSkippedDetail());
        vo.put("chunksPerDoc", task.getChunksPerDoc());
        vo.put("questionsPerChunk", task.getQuestionsPerChunk());
        vo.put("planConfig", task.getPlanConfig());
        vo.put("errorMessage", task.getErrorMessage());
        vo.put("createdAt", task.getCreatedAt());
        vo.put("finishedAt", task.getFinishedAt());
        return vo;
    }

    // ==================== 内部工具 ====================

    private List<Long> resolveDocumentIds(EvalDataset dataset, JsonNode node, List<String> problems) {
        Set<Long> ids = new LinkedHashSet<>();
        JsonNode idNode = node.path("relevant_document_ids");
        if (idNode.isArray()) {
            idNode.forEach(n -> {
                if (n.canConvertToLong()) {
                    ids.add(n.asLong());
                }
            });
        }
        JsonNode sources = node.path("relevant_sources");
        if (sources.isArray()) {
            for (JsonNode sourceNode : sources) {
                String fileName = sourceNode.asText(null);
                if (fileName == null || fileName.isBlank()) {
                    continue;
                }
                List<KnowledgeDocument> matched = documentMapper.selectList(new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getKbId, dataset.getKbId())
                        .eq(KnowledgeDocument::getFileName, fileName.trim()));
                if (matched.isEmpty()) {
                    throw new BusinessException(400, "未找到文档: " + fileName);
                } else {
                    matched.forEach(d -> ids.add(d.getId()));
                    if (matched.size() > 1) {
                        addProblem(problems, fileName + " 命中 " + matched.size() + " 个文档，已全部关联");
                    }
                }
            }
        }
        return new ArrayList<>(ids);
    }

    /** 由证据切片反推所属文档 ID（导入时未显式提供 relevant_document_ids 时使用）。 */
    private List<Long> deriveDocumentIdsFromChunks(List<Long> chunkIds) {
        List<KnowledgeDocumentChunk> chunks = chunkMapper.selectBatchIds(chunkIds);
        return chunks.stream()
                .filter(Objects::nonNull)
                .map(KnowledgeDocumentChunk::getDocumentId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private List<String> readStringList(JsonNode node) {
        if (!node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        node.forEach(n -> values.add(n.asText()));
        return values;
    }

    private List<Long> readLongList(JsonNode node) {
        if (!node.isArray()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>();
        node.forEach(n -> {
            if (n.canConvertToLong()) {
                values.add(n.asLong());
            }
        });
        return values;
    }

    private List<Long> normalizeIds(List<Long> ids) {
        return ids == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(ids));
    }

    /** 证据切片必须存在，且属于当前 Case 选择的相关文档。 */
    private void validateChunkIds(List<Long> relevantDocumentIds, List<Long> relevantChunkIds) {
        if (relevantChunkIds == null || relevantChunkIds.isEmpty()) {
            return;
        }
        List<KnowledgeDocumentChunk> chunks = chunkMapper.selectBatchIds(relevantChunkIds);
        if (chunks.size() != new LinkedHashSet<>(relevantChunkIds).size()) {
            throw new BusinessException(400, "参数校验失败：存在已失效的证据切片，请重新标注");
        }
        Set<Long> docIds = relevantDocumentIds == null ? Set.of() : new LinkedHashSet<>(relevantDocumentIds);
        boolean mismatch = chunks.stream()
                .anyMatch(chunk -> chunk == null || !docIds.contains(chunk.getDocumentId()));
        if (mismatch) {
            throw new BusinessException(400, "参数校验失败：证据切片必须属于已选的相关文档");
        }
    }

    private void addProblem(List<String> problems, String message) {
        if (problems.size() < MAX_MESSAGE_ITEMS) {
            problems.add(message);
        }
    }

    private void validateCase(EvalDataset dataset, String query, List<Long> relevantDocumentIds,
                              List<String> tags) {
        if (query == null || query.isBlank()) {
            throw new BusinessException(400, "参数校验失败：query 不能为空");
        }
        if (relevantDocumentIds == null || relevantDocumentIds.isEmpty()) {
            // 负样本（文档中本无答案）允许不标注相关文档，用于评估系统级拒答
            if (isNegativeCase(tags)) {
                return;
            }
            throw new BusinessException(400, "参数校验失败：relevantDocumentIds 至少 1 个相关文档"
                    + "（负样本请打 " + NO_ANSWER_TAG + " 标签）");
        }
        List<KnowledgeDocument> docs = documentMapper.selectBatchIds(relevantDocumentIds);
        long valid = docs.stream()
                .filter(Objects::nonNull)
                .filter(d -> Objects.equals(d.getKbId(), dataset.getKbId()))
                .count();
        if (valid != relevantDocumentIds.size()) {
            throw new BusinessException(400, "参数校验失败：相关文档必须属于该评测集知识库且未被删除");
        }
    }

    /** 负样本标签：文档中本无答案，期望系统拒答。 */
    public static final String NO_ANSWER_TAG = "no-answer";

    /** 允许的题型；与自动生成器使用的 type 词表保持一致。 */
    public static final List<String> CASE_TYPES =
            List.of("fact", "process", "comparison", "multi-hop", "negative-statement");

    /** 问题反推时必须有至少 2 条证据切片的题型：没有第二个对象/第二处信息就出不了题。 */
    private static final Set<String> QUERY_DRAFT_MIN_TWO_CHUNKS = Set.of("comparison", "multi-hop");

    /** 问题反推时需要放宽切片数上限的题型：跨段信息容易被截断成伪多跳。 */
    private static final Set<String> QUERY_DRAFT_MULTI_CHUNK = Set.of("process", "comparison", "multi-hop");

    /** 题型中文名：只用于拼接给用户看的错误提示。 */
    private static final Map<String, String> QUERY_DRAFT_TYPE_LABELS = Map.of(
            "process", "流程型",
            "comparison", "对比型",
            "multi-hop", "多跳型",
            "negative-statement", "否定型");

    /** 模型判定"证据不足以出该题型"时的针对性提示，避免用户误以为接口故障。 */
    private static final Map<String, String> QUERY_DRAFT_EMPTY_MESSAGES = Map.of(
            "process", "所选证据切片未包含可复述的流程步骤，请换切片或改选题型",
            "comparison", "所选证据切片缺少可对比的两个对象，请换切片或改选题型",
            "multi-hop", "所选证据切片之间构成不了需要串联两处信息的问题，请换切片或改选题型",
            "negative-statement", "所选证据切片中没有明确的不支持 / 不适用表述，请换切片或改选题型");

    /**
     * 题型归一化：去空格、转小写，空串视为未分类；非白名单值直接拒绝，
     * 避免自由文本污染按题型聚合的口径。
     */
    public static String normalizeCaseType(String raw) {
        if (raw == null) {
            return null;
        }
        String type = raw.trim().toLowerCase(Locale.ROOT);
        if (type.isEmpty()) {
            return null;
        }
        if (!CASE_TYPES.contains(type)) {
            throw new BusinessException(400, "参数校验失败：题型只能是 "
                    + String.join(" / ", CASE_TYPES));
        }
        return type;
    }

    /** 是否为负样本 Case（标签含 no-answer，大小写不敏感）。 */
    public static boolean isNegativeCase(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return false;
        }
        return tags.stream().anyMatch(t -> t != null && NO_ANSWER_TAG.equalsIgnoreCase(t.trim()));
    }

    /**
     * 基于证据切片生成标准答案草稿。
     *
     * <p>只返回文本不落库：由用户决定是否采用、编辑后再保存，
     * 避免 LLM 草稿被直接当成人工标注真值。</p>
     */
    public EvalReferenceDraftVO generateReferenceDraft(Long datasetId, EvalReferenceDraftRequest request) {
        EvalDataset dataset = requireDataset(datasetId);
        if (request == null || request.getQuery() == null || request.getQuery().isBlank()) {
            throw new BusinessException(400, "请先填写问题，再生成标准答案");
        }
        List<KnowledgeDocumentChunk> chunks = resolveDraftChunks(dataset,
                request.getRelevantChunkIds(), request.getRelevantDocumentIds(), 5);
        if (chunks.isEmpty()) {
            throw new BusinessException(400, "请先选择证据切片或相关文档，AI 生成需要依据");
        }
        List<TextSegment> segments = chunks.stream()
                .map(chunk -> TextSegment.from(chunk.getText()))
                .toList();
        String draft = answerGenerator.generateReferenceDraft(request.getQuery().trim(), segments,
                dataset.getKbId(), "reference-draft:dataset-" + datasetId);
        if (draft == null || draft.isBlank()) {
            throw new BusinessException(400, "标准答案生成失败，请稍后重试或手动填写");
        }
        return EvalReferenceDraftVO.builder().answer(draft.trim()).build();
    }

    /**
     * 依据证据切片反推问题草稿。
     *
     * <p>与标准答案草稿相反：以切片为输入、问题为输出。必须显式标注证据切片，
     * 不做文档级退化，避免用整篇文档出题导致问题与标注切片对不上。
     * 支持按题型（流程/对比/多跳/否定）出题，对比与多跳至少需要两条切片。</p>
     */
    public EvalQueryDraftVO generateQueryDraft(Long datasetId, EvalQueryDraftRequest request) {
        EvalDataset dataset = requireDataset(datasetId);
        List<Long> chunkIds = request == null ? null : request.getRelevantChunkIds();
        if (chunkIds == null || chunkIds.isEmpty()) {
            throw new BusinessException(400, "请先选择证据切片，再让 AI 反推问题");
        }
        String caseType = normalizeQueryDraftCaseType(request.getCaseType());
        List<Long> distinctChunkIds = chunkIds.stream().filter(Objects::nonNull).distinct().toList();
        if (caseType != null && QUERY_DRAFT_MIN_TWO_CHUNKS.contains(caseType)
                && distinctChunkIds.size() < 2) {
            throw new BusinessException(400, QUERY_DRAFT_TYPE_LABELS.get(caseType)
                    + "至少需要 2 条证据切片，请再多选一条");
        }
        // 不可变集合（Set.of）不接受 null 查询键，未指定题型时直接走默认上限
        int chunkLimit = caseType != null && QUERY_DRAFT_MULTI_CHUNK.contains(caseType) ? 8 : 5;
        List<KnowledgeDocumentChunk> chunks = resolveDraftChunks(dataset, distinctChunkIds, List.of(), chunkLimit);
        if (chunks.isEmpty()) {
            throw new BusinessException(400, "所选证据切片不存在或不属于该知识库");
        }
        String content = chunks.stream()
                .map(KnowledgeDocumentChunk::getText)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        String refId = "query-draft:dataset-" + datasetId + (caseType == null ? "" : ":" + caseType);
        String draft = caseGenerator.generateQuestionDraft(content, caseType, dataset.getKbId(), refId);
        if (draft == null || draft.isBlank()) {
            String emptyMessage = caseType == null ? null : QUERY_DRAFT_EMPTY_MESSAGES.get(caseType);
            throw new BusinessException(400, emptyMessage != null
                    ? emptyMessage : "问题生成失败，请稍后重试或手动填写");
        }
        return EvalQueryDraftVO.builder().query(draft.trim()).caseType(caseType).build();
    }

    /** 出题题型归一化：仅允许白名单取值，空串与 fact 都视为自动（沿用单点事实规则）。 */
    private String normalizeQueryDraftCaseType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String type = normalizeCaseType(raw);
        return "fact".equals(type) ? null : type;
    }

    /** 优先取标注的证据切片；未标注时退化为所关联文档的前若干切片。 */
    private List<KnowledgeDocumentChunk> resolveDraftChunks(EvalDataset dataset,
                                                            List<Long> relevantChunkIds,
                                                            List<Long> relevantDocumentIds,
                                                            int chunkLimit) {
        List<Long> chunkIds = relevantChunkIds == null
                ? List.of()
                : relevantChunkIds.stream()
                        .filter(java.util.Objects::nonNull)
                        .distinct()
                        .limit(chunkLimit)
                        .toList();
        List<KnowledgeDocumentChunk> chunks = chunkIds.isEmpty()
                ? List.of()
                : chunkMapper.selectBatchIds(chunkIds);
        if (chunks.isEmpty() && relevantDocumentIds != null
                && !relevantDocumentIds.isEmpty()) {
            chunks = chunkMapper.selectList(new LambdaQueryWrapper<KnowledgeDocumentChunk>()
                    .in(KnowledgeDocumentChunk::getDocumentId, relevantDocumentIds)
                    .orderByAsc(KnowledgeDocumentChunk::getId)
                    .last("LIMIT " + chunkLimit));
        }
        if (chunks.isEmpty()) {
            return List.of();
        }
        // 只允许使用当前评测集所属知识库的切片，避免越权读取其他库内容
        Set<Long> docIds = chunks.stream()
                .map(KnowledgeDocumentChunk::getDocumentId)
                .collect(java.util.stream.Collectors.toSet());
        Set<Long> ownedDocIds = documentMapper.selectBatchIds(docIds).stream()
                .filter(doc -> java.util.Objects.equals(doc.getKbId(), dataset.getKbId()))
                .map(doc -> doc.getId())
                .collect(java.util.stream.Collectors.toSet());
        return chunks.stream()
                .filter(chunk -> ownedDocIds.contains(chunk.getDocumentId()))
                .filter(chunk -> chunk.getText() != null && !chunk.getText().isBlank())
                .toList();
    }

    private EvalDataset requireDataset(Long id) {
        EvalDataset dataset = id == null ? null : datasetMapper.selectById(id);
        if (dataset == null || (dataset.getIsDeleted() != null && dataset.getIsDeleted() == 1)) {
            throw new BusinessException(400, "评测集不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), dataset.getKbId(), Role.VIEWER);
        return dataset;
    }

    private EvalCase requireCase(Long datasetId, Long caseId) {
        EvalCase evalCase = caseMapper.selectById(caseId);
        if (evalCase == null || !Objects.equals(evalCase.getDatasetId(), datasetId)
                || (evalCase.getIsDeleted() != null && evalCase.getIsDeleted() == 1)) {
            throw new BusinessException(400, "Case 不存在");
        }
        return evalCase;
    }

    private void checkManagePermission(EvalDataset dataset) {
        Long userId = SecurityUtils.getCurrentUserId();
        if (Objects.equals(dataset.getCreatedBy(), userId)) {
            return;
        }
        User user = userMapper.selectById(userId);
        if (user == null || !"ADMIN".equals(user.getRole())) {
            throw new BusinessException(403, "仅评测集创建人或管理员可删除");
        }
    }

    private void checkKbVisible(Set<Long> visibleKbIds, Long kbId) {
        if (!visibleKbIds.contains(kbId)) {
            throw new BusinessException(403, "无权限访问该知识库");
        }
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

    /** 已确认、可参与跑批的 Case 数。 */
    private int reviewedCaseCount(Long datasetId) {
        Long count = caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, datasetId)
                .eq(EvalCase::getIsDeleted, 0)
                .eq(EvalCase::getReviewed, true));
        return count == null ? 0 : count.intValue();
    }

    private EvalRun latestRun(Long datasetId) {
        List<EvalRun> runs = runMapper.selectList(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getDatasetId, datasetId)
                .orderByDesc(EvalRun::getId)
                .last("LIMIT 1"));
        return runs.isEmpty() ? null : runs.get(0);
    }

    private EvalDatasetVO toVO(EvalDataset dataset, String kbName, EvalRun lastRun) {
        return EvalDatasetVO.builder()
                .id(dataset.getId())
                .kbId(dataset.getKbId())
                .kbName(kbName)
                .name(dataset.getName())
                .description(dataset.getDescription())
                .caseCount(dataset.getCaseCount())
                .reviewedCaseCount(reviewedCaseCount(dataset.getId()))
                .lastRunAt(lastRun == null ? null
                        : (lastRun.getFinishedAt() != null ? lastRun.getFinishedAt() : lastRun.getStartedAt()))
                .lastRunState(lastRun == null ? null : lastRun.getState())
                .createdAt(dataset.getCreatedAt())
                .updatedAt(dataset.getUpdatedAt())
                .build();
    }

    private EvalCaseVO toCaseVO(EvalCase evalCase, Map<Long, KnowledgeDocument> docs) {
        List<EvalCaseVO.DocBrief> briefs = new ArrayList<>();
        if (evalCase.getRelevantDocumentIds() != null) {
            for (Long docId : evalCase.getRelevantDocumentIds()) {
                KnowledgeDocument doc = docs.get(docId);
                String name = doc == null ? "(已删除)"
                        : (doc.getTitle() != null && !doc.getTitle().isBlank() ? doc.getTitle() : doc.getFileName());
                briefs.add(EvalCaseVO.DocBrief.builder().id(docId).name(name).build());
            }
        }
        return EvalCaseVO.builder()
                .id(evalCase.getId())
                .query(evalCase.getQuery())
                .relevantDocumentIds(evalCase.getRelevantDocumentIds())
                .relevantChunkIds(evalCase.getRelevantChunkIds())
                .referenceAnswer(evalCase.getReferenceAnswer())
                .caseType(evalCase.getCaseType())
                .reviewed(evalCase.getReviewed())
                .relevantDocuments(briefs)
                .tags(evalCase.getTags())
                .sortOrder(evalCase.getSortOrder())
                .createdAt(evalCase.getCreatedAt())
                .build();
    }

    private Map<Long, KnowledgeDocument> documents(Set<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        return documentMapper.selectBatchIds(ids).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(KnowledgeDocument::getId, d -> d, (a, b) -> a));
    }

    private String kbName(Long kbId) {
        KnowledgeBase kb = kbId == null ? null : kbMapper.selectById(kbId);
        return kb == null ? null : kb.getName();
    }

    private Map<Long, String> kbNames(Set<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return Map.of();
        }
        return kbMapper.selectBatchIds(kbIds).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(KnowledgeBase::getId, KnowledgeBase::getName, (a, b) -> a));
    }
}
