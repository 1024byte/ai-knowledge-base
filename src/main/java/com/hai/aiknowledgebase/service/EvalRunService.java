package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.config.ThresholdsConfig;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunCaseDetailVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunCaseVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.dto.eval.EvalRunCreateRequest;
import com.hai.aiknowledgebase.dto.eval.EvalRunDetailVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunVO;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalCase;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.mapper.handler.JsonbTypeHandler;
import com.hai.aiknowledgebase.model.ModelConfigService;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.DataValidationHelper;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 评测运行创建、查询、取消、删除与导出。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalRunService {

    private static final Set<String> STRATEGIES = Set.of("hybrid", "vector", "bm25");
    private static final Set<String> RERANK_STAGES = Set.of("fuse_rerank", "rerank_fuse");
    private static final Set<String> RUN_STATES = Set.of("PENDING", "RUNNING", "SUCCESS", "FAILED", "CANCELED");
    private static final int MAX_CASES = 500;

    private final EvalRunMapper runMapper;
    private final EvalRunCaseMapper runCaseMapper;
    private final EvalBaselineMapper baselineMapper;
    private final EvalDatasetMapper datasetMapper;
    private final EvalCaseMapper caseMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final UserMapper userMapper;
    private final KbPermissionService kbPermissionService;
    private final ParamService paramService;
    private final ParamValueProvider paramValueProvider;
    private final ThresholdsConfig thresholdsConfig;
    private final EvalRunExecutor runExecutor;
    private final ModelConfigService modelConfigService;

    private final ObjectMapper objectMapper = JsonbTypeHandler.mapper();

    public Long create(EvalRunCreateRequest request) {
        if (request == null || request.getDatasetId() == null) {
            throw new BusinessException(400, "参数校验失败：datasetId 不能为空");
        }
        EvalDataset dataset = requireDataset(request.getDatasetId());
        if (request.getName() == null || request.getName().isBlank()) {
            throw new BusinessException(400, "参数校验失败：name 不能为空");
        }
        List<EvalCase> cases = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getDatasetId, dataset.getId())
                .eq(EvalCase::getIsDeleted, 0)
                .eq(EvalCase::getReviewed, true)
                .orderByAsc(EvalCase::getSortOrder)
                .orderByAsc(EvalCase::getId));
        if (cases.isEmpty()) {
            Long pending = caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>()
                    .eq(EvalCase::getDatasetId, dataset.getId())
                    .eq(EvalCase::getIsDeleted, 0)
                    .eq(EvalCase::getReviewed, false));
            if (pending != null && pending > 0) {
                throw new BusinessException(400, "评测集有 " + pending
                        + " 条待确认 Case，请先在用例列表确认后再运行");
            }
            throw new BusinessException(400, "评测集没有可运行的 Case");
        }
        if (cases.size() > MAX_CASES) {
            throw new BusinessException(400, "单次运行最多 " + MAX_CASES + " 条 Case");
        }
        ensureNoActiveRun();

        EvalRunConfig config = normalizeConfig(request);
        EvalRun run = EvalRun.builder()
                .datasetId(dataset.getId())
                .kbId(dataset.getKbId())
                .name(request.getName().trim())
                .state("PENDING")
                .progress(0)
                .totalCases(cases.size())
                .successCount(0)
                .failedCount(0)
                .configSnapshot(config)
                .paramSnapshot(buildParamSnapshot())
                .configHash(configHash(config))
                .createdBy(SecurityUtils.getCurrentUserId())
                .createdByName(SecurityUtils.getCurrentUsername())
                .createdAt(LocalDateTime.now())
                .build();
        try {
            runMapper.insert(run);
        } catch (DuplicateKeyException e) {
            throw activeRunError();
        }

        try {
            runExecutor.submit(run.getId());
        } catch (TaskRejectedException e) {
            markStartFailed(run.getId(), "评测任务提交被拒绝");
            throw activeRunError();
        } catch (RuntimeException e) {
            markStartFailed(run.getId(), errorMessage(e));
            throw new BusinessException(500, "评测启动失败: " + errorMessage(e));
        }
        return run.getId();
    }

    /**
     * 构建评测参数快照：检索参数 + 当前生效的模型配置 ID。
     *
     * <p>加入 {@code model.*.id} 伪参数后，运行期间的模型选择被冻结，
     * 避免同一批 Case 横跨两套模型导致指标不可比。</p>
     */
    private Map<String, String> buildParamSnapshot() {
        Map<String, String> snapshot = new HashMap<>(paramService.resolveAll(null));
        modelConfigService.activeIdSnapshot()
                .forEach((type, id) -> snapshot.put("model." + type + ".id", id));
        return snapshot;
    }

    /** 配置快照指纹，用于趋势图按同一套配置过滤。 */
    private String configHash(EvalRunConfig config) {
        try {
            return DigestUtils.md5DigestAsHex(objectMapper.writeValueAsBytes(config));
        } catch (Exception e) {
            log.warn("评测配置指纹计算失败", e);
            return null;
        }
    }

    public Map<String, Object> list(Long datasetId, Long kbId, String state,
                                    LocalDateTime startAt, LocalDateTime endAt,
                                    Integer page, Integer size) {
        int pageNum = normalizePage(page);
        int pageSize = normalizeSize(size, 20);
        if (startAt != null && endAt != null && startAt.isAfter(endAt)) {
            throw new BusinessException(400, "startAt 不能晚于 endAt");
        }
        Set<Long> visibleKbIds = new LinkedHashSet<>(kbPermissionService.getVisibleKbIds(
                SecurityUtils.getCurrentUserId()));
        if (visibleKbIds.isEmpty() || (kbId != null && !visibleKbIds.contains(kbId))) {
            return pageResult(0, List.of());
        }

        LambdaQueryWrapper<EvalRun> wrapper = new LambdaQueryWrapper<EvalRun>()
                .select(EvalRun::getId, EvalRun::getDatasetId, EvalRun::getKbId, EvalRun::getName,
                        EvalRun::getState, EvalRun::getProgress, EvalRun::getTotalCases,
                        EvalRun::getHitRateAt5, EvalRun::getMetricsSummary,
                        EvalRun::getAvgMs, EvalRun::getTotalMs,
                        EvalRun::getIsRelease, EvalRun::getVersionLabel,
                        EvalRun::getCreatedByName, EvalRun::getStartedAt, EvalRun::getFinishedAt,
                        EvalRun::getCreatedAt)
                .eq(datasetId != null, EvalRun::getDatasetId, datasetId)
                .ge(startAt != null, EvalRun::getCreatedAt, startAt)
                .le(endAt != null, EvalRun::getCreatedAt, endAt)
                .orderByDesc(EvalRun::getId);
        if (kbId != null) {
            wrapper.eq(EvalRun::getKbId, kbId);
        } else {
            wrapper.in(EvalRun::getKbId, visibleKbIds);
        }
        List<String> states = parseStates(state);
        if (!states.isEmpty()) {
            wrapper.in(EvalRun::getState, states);
        }

        Page<EvalRun> entityPage = runMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        List<EvalRun> runs = entityPage.getRecords();
        Map<Long, String> datasetNames = datasetNames(runs);
        Map<Long, String> kbNames = kbNames(runs);
        List<EvalRunVO> records = runs.stream()
                .map(run -> toVO(run, datasetNames.get(run.getDatasetId()), kbNames.get(run.getKbId())))
                .collect(Collectors.toList());
        enrichBaselineInfo(records);
        return pageResult(entityPage.getTotal(), records);
    }

    public EvalRunDetailVO detail(Long id) {
        EvalRun run = requireRun(id);
        return toDetail(run, datasetName(run.getDatasetId()), kbName(run.getKbId()));
    }

    public void cancel(Long id) {
        requireRun(id);
        LocalDateTime now = LocalDateTime.now();
        int updated = runMapper.update(null, new LambdaUpdateWrapper<EvalRun>()
                .eq(EvalRun::getId, id)
                .in(EvalRun::getState, "PENDING", "RUNNING")
                .set(EvalRun::getState, "CANCELED")
                .set(EvalRun::getFinishedAt, now));
        if (updated == 0) {
            throw new BusinessException(400, "运行已结束，无法取消");
        }
        runExecutor.requestCancel(id);
    }

    @Transactional
    public void delete(Long id) {
        EvalRun run = requireRun(id);
        Long userId = SecurityUtils.getCurrentUserId();
        if (!Objects.equals(run.getCreatedBy(), userId) && !isGlobalAdmin(userId)) {
            throw new BusinessException(403, "仅运行创建人或管理员可删除");
        }
        if ("PENDING".equals(run.getState()) || "RUNNING".equals(run.getState())) {
            throw new BusinessException(400, "运行未结束，请先取消");
        }
        Long baselineCount = baselineMapper.selectCount(new LambdaQueryWrapper<EvalBaseline>()
                .eq(EvalBaseline::getRunId, id));
        if (baselineCount != null && baselineCount > 0) {
            throw new BusinessException(400, "该运行已被基线引用，请先删除对应基线");
        }
        runCaseMapper.delete(new LambdaQueryWrapper<EvalRunCase>().eq(EvalRunCase::getRunId, id));
        runMapper.deleteById(id);
    }

    public Map<String, Object> cases(Long runId, Integer page, Integer size,
                                     Boolean onlyMissed, Boolean onlyFailed, String tag) {
        EvalRun run = requireRun(runId);
        int pageNum = normalizePage(page);
        int pageSize = normalizeSize(size, 50);
        LambdaQueryWrapper<EvalRunCase> wrapper = caseQuery(runId);
        if (Boolean.TRUE.equals(onlyFailed)) {
            wrapper.isNotNull(EvalRunCase::getErrorMessage);
        }
        if (Boolean.TRUE.equals(onlyMissed)) {
            applyMissedFilter(wrapper, EvalMetricRegistry.levelOf(run.getMetricsSummary()));
        }
        addTagFilter(wrapper, tag);
        Page<EvalRunCase> entityPage = runCaseMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        List<EvalRunCaseVO> records = entityPage.getRecords().stream()
                .map(this::toCaseVO)
                .collect(Collectors.toList());
        return pageResult(entityPage.getTotal(), records);
    }

    /**
     * 「仅未命中」按当前主口径过滤。
     *
     * <p>主口径可能是内容级/切片级：若一律按文档级 {@code firstHitRank} 过滤，
     * 「文档召回到了但证据段落没排上来」的 Case 会被漏掉，而这正是最需要排查的样本。</p>
     */
    private void applyMissedFilter(LambdaQueryWrapper<EvalRunCase> wrapper, EvalMetricRegistry.Level level) {
        wrapper.isNull(EvalRunCase::getErrorMessage)
                .ne(EvalRunCase::getHitLevel, "NEGATIVE");
        if (level == EvalMetricRegistry.Level.CONTENT) {
            // 有内容级数据的 Case 看内容级排名；未标注切片的 Case 回退文档级
            wrapper.and(w -> w
                    .and(c -> c.isNotNull(EvalRunCase::getContentHitAtK)
                            .isNull(EvalRunCase::getContentFirstHitRank))
                    .or(c -> c.isNull(EvalRunCase::getContentHitAtK)
                            .isNull(EvalRunCase::getFirstHitRank)));
        } else if (level == EvalMetricRegistry.Level.CHUNK) {
            // 有切片标注的 Case 看切片级排名；其余回退文档级
            wrapper.and(w -> w
                    .and(c -> c.eq(EvalRunCase::getHitLevel, "CHUNK")
                            .isNull(EvalRunCase::getChunkFirstHitRank))
                    .or(c -> c.ne(EvalRunCase::getHitLevel, "CHUNK")
                            .isNull(EvalRunCase::getFirstHitRank)));
        } else {
            wrapper.isNull(EvalRunCase::getFirstHitRank);
        }
    }

    public EvalRunCaseDetailVO caseDetail(Long runId, Long caseId) {
        requireRun(runId);
        EvalRunCase runCase = runCaseMapper.selectOne(new LambdaQueryWrapper<EvalRunCase>()
                .eq(EvalRunCase::getRunId, runId)
                .eq(EvalRunCase::getCaseId, caseId)
                .last("LIMIT 1"));
        if (runCase == null) {
            throw new BusinessException(400, "运行 Case 不存在");
        }
        return toCaseDetail(runCase);
    }

    public String exportJson(Long runId) {
        EvalRunDetailVO run = detail(runId);
        List<EvalRunCaseVO> cases = listAllCases(runId, null, null, null).stream()
                .map(this::toCaseVO)
                .collect(Collectors.toList());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run", run);
        payload.put("cases", cases);
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception e) {
            throw new BusinessException(500, "导出失败: " + errorMessage(e));
        }
    }

    public byte[] exportCsv(Long runId) {
        requireRun(runId);
        List<EvalRunCase> cases = listAllCases(runId, null, null, null);
        StringBuilder csv = new StringBuilder("\uFEFF");
        List<String> header = new ArrayList<>(List.of("caseId", "query", "caseType", "tags", "negative", "refused",
                "refusalReason", "hitLevel", "hit", "firstHitRank", "hit@1", "hit@3", "hit@5", "hit@10",
                "recall@5", "ndcg@10", "mrr", "totalMs", "rewritePath", "rewrittenQuery",
                "referenceAnswer", "generatedAnswer", "retrievedCount"));
        for (int i = 1; i <= EXPORT_TOP_N; i++) {
            header.add("top" + i + "ChunkId");
            header.add("top" + i + "Source");
            header.add("top" + i + "Score");
            header.add("top" + i + "RerankScore");
            header.add("top" + i + "Content");
        }
        header.add("errorMessage");
        appendCsvRow(csv, header.toArray());

        for (EvalRunCase c : cases) {
            List<Object> row = new ArrayList<>();
            row.add(c.getCaseId());
            row.add(c.getQuery());
            row.add(c.getCaseType());
            row.add(join(c.getTags()));
            row.add(EvalDatasetService.isNegativeCase(c.getTags()));
            row.add(c.getRefused());
            row.add(c.getRefusalReason());
            row.add(c.getHitLevel());
            row.add(c.getFirstHitRank() != null);
            row.add(c.getFirstHitRank());
            row.add(hitAt(c, "1"));
            row.add(hitAt(c, "3"));
            row.add(hitAt(c, "5"));
            row.add(hitAt(c, "10"));
            row.add(c.getRecallAt5());
            row.add(c.getNdcgAt10());
            row.add(c.getMrr());
            row.add(c.getTotalMs());
            row.add(c.getRewritePath());
            row.add(c.getRewrittenQuery());
            row.add(c.getReferenceAnswer());
            row.add(c.getGeneratedAnswer());

            List<RecallTestResponse.RecallResultItem> finalResults = finalResults(c);
            row.add(finalResults.size());
            for (int i = 0; i < EXPORT_TOP_N; i++) {
                RecallTestResponse.RecallResultItem item = i < finalResults.size() ? finalResults.get(i) : null;
                row.add(item == null ? null : item.getChunkId());
                row.add(item == null ? null : item.getSource());
                row.add(item == null ? null : item.getScore());
                row.add(item == null ? null : item.getRerankScore());
                row.add(item == null ? null : item.getContent());
            }
            row.add(c.getErrorMessage());
            appendCsvRow(csv, row.toArray());
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 导出评分底稿时附带的召回片段条数。 */
    private static final int EXPORT_TOP_N = 5;

    private List<RecallTestResponse.RecallResultItem> finalResults(EvalRunCase c) {
        if (c.getResultSnapshot() == null || c.getResultSnapshot().getResults() == null
                || c.getResultSnapshot().getResults().getFinalResults() == null) {
            return List.of();
        }
        return c.getResultSnapshot().getResults().getFinalResults();
    }

    private Object hitAt(EvalRunCase c, String k) {
        return c.getHitAtK() == null ? null : c.getHitAtK().get(k);
    }

    // ==================== 人工评分底稿（xlsx，双 Sheet） ====================

    private static final String[] REVIEW_HEADERS = {
            "序号", "caseId", "问题", "标签", "题型", "负样本", "标准答案", "模型答案",
            "系统是否拒答", "拒答原因", "Hit@5", "首个命中排名", "MRR", "NDCG@10", "耗时(ms)",
            "TopN 召回片段（编号 / 分数 / 精排分 / 来源 / 正文）",
            "【人工】忠实度(0/1/2)", "【人工】引用准确性(0/1/2)", "【人工】拒答判定",
            "【人工】否定型是否错误肯定", "备注"
    };

    /** 人工评分列起始下标：前 16 列由系统生成，后 5 列留给评分人 */
    private static final int REVIEW_MANUAL_START = 16;

    /** 题型中文名，与前端 caseTypeLabel 保持一致；空值统一显示未分类。 */
    private static final Map<String, String> CASE_TYPE_LABELS = Map.of(
            "fact", "事实型",
            "process", "流程型",
            "comparison", "对比型",
            "multi-hop", "多跳型",
            "negative-statement", "否定型");

    /**
     * 导出人工评分底稿：Sheet1 为逐题证据 + 空白评分列，Sheet2 为评分标准与汇总公式。
     * 用于答案级人工评估（忠实度 / 引用准确性 / 拒答判定），系统不落库评分结果。
     *
     * @param topN 附带召回片段条数，默认 5，取值限制 1~10；多跳/对比型建议 10
     */
    public byte[] exportReviewXlsx(Long runId, Integer topN) {
        requireRun(runId);
        int resolvedTopN = topN == null ? EXPORT_TOP_N : Math.max(1, Math.min(10, topN));
        List<EvalRunCase> cases = listAllCases(runId, null, null, null);
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            buildReviewSheet(workbook, cases, resolvedTopN);
            buildGuideSheet(workbook);
            workbook.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("导出评分底稿失败: runId={}", runId, e);
            throw new BusinessException(500, "导出评分底稿失败：" + e.getMessage());
        }
    }

    private void buildReviewSheet(XSSFWorkbook workbook, List<EvalRunCase> cases, int topN) {
        XSSFSheet sheet = workbook.createSheet("评分表");
        CellStyle headerStyle = headerStyle(workbook, IndexedColors.DARK_BLUE);
        CellStyle manualHeaderStyle = headerStyle(workbook, IndexedColors.ORANGE);
        CellStyle bodyStyle = bodyStyle(workbook);

        Row header = sheet.createRow(0);
        header.setHeightInPoints(32);
        for (int i = 0; i < REVIEW_HEADERS.length; i++) {
            Cell cell = header.createCell(i);
            cell.setCellValue(i == 15
                    ? "Top" + topN + " 召回片段（编号 / 分数 / 精排分 / 来源 / 正文）"
                    : REVIEW_HEADERS[i]);
            cell.setCellStyle(i >= REVIEW_MANUAL_START ? manualHeaderStyle : headerStyle);
        }

        int maxRow = Math.max(cases.size(), 1);
        for (int i = 0; i < cases.size(); i++) {
            EvalRunCase c = cases.get(i);
            Row row = sheet.createRow(i + 1);
            row.setHeightInPoints(110);
            List<RecallTestResponse.RecallResultItem> finalResults = finalResults(c);

            Object[] values = {
                    i + 1,
                    c.getCaseId(),
                    c.getQuery(),
                    join(c.getTags()),
                    caseTypeText(c.getCaseType()),
                    EvalDatasetService.isNegativeCase(c.getTags()) ? "是" : "否",
                    referenceAnswerText(c),
                    c.getGeneratedAnswer(),
                    Boolean.TRUE.equals(c.getRefused()) ? "是" : "否",
                    refusalReasonText(c.getRefusalReason()),
                    "true".equalsIgnoreCase(String.valueOf(hitAt(c, "5"))) ? "是" : "否",
                    c.getFirstHitRank(),
                    c.getMrr(),
                    c.getNdcgAt10(),
                    c.getTotalMs(),
                    buildReviewTopText(finalResults, topN)
            };
            for (int col = 0; col < values.length; col++) {
                Cell cell = row.createCell(col);
                writeReviewCell(cell, values[col]);
                cell.setCellStyle(bodyStyle);
            }
            // 人工评分五列留空，仅套用边框与居中
            for (int col = REVIEW_MANUAL_START; col < REVIEW_HEADERS.length; col++) {
                Cell cell = row.createCell(col);
                cell.setCellStyle(bodyStyle);
            }
        }

        int[] widths = {6, 8, 40, 14, 12, 8, 40, 50, 11, 16, 8, 10, 9, 10, 10, 110, 14, 16, 14, 18, 20};
        for (int i = 0; i < widths.length; i++) {
            sheet.setColumnWidth(i, widths[i] * 256);
        }
        sheet.createFreezePane(3, 1);

        // 只允许 0/1/2 的整数评分，避免后续汇总公式取到非法值
        addIntegerValidation(sheet, 16, 17, maxRow);
        addListValidation(sheet, 18, maxRow, "正确拒答", "该拒不拒", "误拒", "不适用");
        addListValidation(sheet, 19, maxRow, "是", "否", "不适用");
    }

    /** 题型列文案：未分类与未知题型都返回可读文本，避免出现空白单元格。 */
    private String caseTypeText(String caseType) {
        if (caseType == null || caseType.isBlank()) {
            return "未分类";
        }
        return CASE_TYPE_LABELS.getOrDefault(caseType, caseType);
    }

    /**
     * 标准答案列文案：无标准答案的正样本显式标注，避免评分人误以为漏填。
     * 负样本本就不该有标准答案，保持留空。
     */
    private String referenceAnswerText(EvalRunCase c) {
        if (c.getReferenceAnswer() != null && !c.getReferenceAnswer().isBlank()) {
            return c.getReferenceAnswer();
        }
        return EvalDatasetService.isNegativeCase(c.getTags()) ? null : "（无标准答案，未纳入语义评分）";
    }

    private void buildGuideSheet(XSSFWorkbook workbook) {
        XSSFSheet sheet = workbook.createSheet("评分标准");
        CellStyle titleStyle = headerStyle(workbook, IndexedColors.DARK_BLUE);
        CellStyle bodyStyle = bodyStyle(workbook);

        String[][] rows = {
                {"项目", "取值", "判定标准", "备注"},
                {"忠实度", "2", "全部事实性断言都能在召回片段中找到原文依据", "允许同义改写，不要求字面一致"},
                {"忠实度", "1", "主结论有依据，但存在推断、外推或细节缺失", "如把两段内容合并推理得出结论"},
                {"忠实度", "0", "至少一处事实性断言无依据，或与原文矛盾", "典型幻觉：数字、结论、条件被编造"},
                {"引用准确性", "2", "每个 [n] 都指向能支撑该句的片段", "按内容比对，系统未保存 [n]→切片映射"},
                {"引用准确性", "1", "部分引用错位、漏标，或指向的片段只部分支撑", ""},
                {"引用准确性", "0", "引用与内容无关，或编号不存在/编造", ""},
                {"拒答判定", "正确拒答", "负样本（负样本列为“是”）且系统拒答", ""},
                {"拒答判定", "该拒不拒", "负样本但系统给出了答案", "对应系统能力缺口"},
                {"拒答判定", "误拒", "正样本（负样本列为“否”）但系统拒答", "对应拒答阈值过严"},
                {"拒答判定", "不适用", "正样本且系统正常作答", "无需计入拒答指标"},
                {"否定型判定", "是", "文档明确说不支持/不包含，模型却给出了肯定答案", "仅否定型（negative-statement）题目填写"},
                {"否定型判定", "否", "否定型题目，模型正确表达“不支持”", ""},
                {"否定型判定", "不适用", "非否定型题目", "保持为空也可"},
                {"", "", "", ""},
                {"汇总公式", "忠实率", "=COUNTIF(Q:Q,2)/COUNTA(Q:Q)", "Q 列为忠实度列"},
                {"汇总公式", "平均忠实度", "=AVERAGE(Q:Q)", ""},
                {"汇总公式", "引用准确率", "=COUNTIF(R:R,2)/COUNTA(R:R)", "R 列为引用准确性列"},
                {"汇总公式", "拒答准确率", "=COUNTIF(S:S,\"正确拒答\")/COUNTIF(F:F,\"是\")", "F 列为负样本列"},
                {"汇总公式", "误拒率", "=COUNTIF(S:S,\"误拒\")/COUNTIF(F:F,\"否\")", ""},
                {"汇总公式", "否定型误肯定率", "=COUNTIF(T:T,\"是\")/COUNTIF(T:T,\"否\")", "T 列为否定型判定列"},
                {"", "", "", ""},
                {"盲评建议", "隐藏系统指标列", "I~O 列（是否拒答、原因、Hit@5、排名、MRR、NDCG、耗时）", "避免评分人被系统结果引导"},
                {"盲评建议", "双人独立评分", "两名评分人各自填写，分歧由第三人仲裁", "可按 (一致数/总数) 或 Cohen's Kappa 报告一致性"},
                {"口径提醒", "TopN 片段", "多跳/对比型建议导出 Top10，避免第二证据落在 Top5 之外", "导出时可选 Top5 / Top10"},
                {"口径提醒", "答案质量", "系统不再输出字面覆盖率，答案正确性以人工评分为准", "同义改写会让字面覆盖严重低估，堆砌上下文会虚高"},
                {"口径提醒", "无标准答案", "标准答案列显示「（无标准答案，未纳入语义评分）」的 Case", "不参与语义评分均值，需人工判断是否需要补齐"},
                {"口径提醒", "[n] 编号", "导出片段按检索排名排列，与答案中 [n] 可能不一致", "引用准确性按内容判断"},
                {"口径提醒", "负样本", "评测集中 tags 含 no-answer 的 Case", "不参与 Hit/Recall/MRR/NDCG 统计"}
        };

        for (int i = 0; i < rows.length; i++) {
            Row row = sheet.createRow(i);
            row.setHeightInPoints(i == 0 ? 26 : 22);
            for (int j = 0; j < rows[i].length; j++) {
                Cell cell = row.createCell(j);
                cell.setCellValue(rows[i][j]);
                cell.setCellStyle(i == 0 ? titleStyle : bodyStyle);
            }
        }
        sheet.setColumnWidth(0, 14 * 256);
        sheet.setColumnWidth(1, 16 * 256);
        sheet.setColumnWidth(2, 78 * 256);
        sheet.setColumnWidth(3, 44 * 256);
        sheet.createFreezePane(0, 1);
    }

    private CellStyle headerStyle(XSSFWorkbook workbook, IndexedColors color) {
        CellStyle style = workbook.createCellStyle();
        style.setFillForegroundColor(color.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setWrapText(true);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        Font font = workbook.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        style.setFont(font);
        return style;
    }

    private CellStyle bodyStyle(XSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        style.setVerticalAlignment(VerticalAlignment.TOP);
        style.setWrapText(true);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        return style;
    }

    private void writeReviewCell(Cell cell, Object value) {
        if (value == null) {
            cell.setBlank();
        } else if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else {
            cell.setCellValue(safeCellText(String.valueOf(value)));
        }
    }

    private String safeCellText(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 32000 ? text : text.substring(0, 32000) + "…";
    }

    /** 前 N 条召回片段拼成单元格文本，便于逐句核对答案依据。多跳/对比型建议 N=10。 */
    private String buildReviewTopText(List<RecallTestResponse.RecallResultItem> finalResults, int topN) {
        if (finalResults.isEmpty()) {
            return "（无召回结果）";
        }
        int limit = Math.min(finalResults.size(), topN);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            RecallTestResponse.RecallResultItem item = finalResults.get(i);
            text.append('[').append(i + 1).append("] ");
            text.append("分数=").append(item.getScore() == null ? "-" : item.getScore());
            text.append(" / 精排=").append(item.getRerankScore() == null ? "-" : item.getRerankScore());
            text.append(" / 来源=").append(item.getSource() == null ? "-" : item.getSource());
            text.append('\n');
            text.append(item.getContent() == null ? "（空）" : item.getContent());
            if (i < limit - 1) {
                text.append("\n\n");
            }
        }
        return safeCellText(text.toString());
    }

    private String refusalReasonText(String reason) {
        if (reason == null) {
            return "";
        }
        return switch (reason) {
            case "NO_RESULT" -> "检索无结果";
            case "TOO_FEW_EVIDENCE" -> "证据条数不足";
            case "LOW_RERANK_SCORE" -> "精排置信度不足";
            case "LOW_VECTOR_SCORE" -> "向量相似度不足";
            default -> reason;
        };
    }

    private void addIntegerValidation(XSSFSheet sheet, int firstCol, int lastCol, int lastRow) {
        DataValidationHelper helper = sheet.getDataValidationHelper();
        DataValidationConstraint constraint = helper.createIntegerConstraint(
                DataValidationConstraint.OperatorType.BETWEEN, "0", "2");
        DataValidation validation = helper.createValidation(
                constraint, new CellRangeAddressList(1, Math.max(lastRow, 1), firstCol, firstCol));
        validation.setShowErrorBox(true);
        validation.setErrorStyle(DataValidation.ErrorStyle.STOP);
        validation.createErrorBox("分值不合法", "请填写 0、1 或 2");
        sheet.addValidationData(validation);
        if (lastCol != firstCol) {
            DataValidation second = helper.createValidation(
                    constraint, new CellRangeAddressList(1, Math.max(lastRow, 1), lastCol, lastCol));
            second.setShowErrorBox(true);
            second.createErrorBox("分值不合法", "请填写 0、1 或 2");
            sheet.addValidationData(second);
        }
    }

    private void addListValidation(XSSFSheet sheet, int col, int lastRow, String... options) {
        DataValidationHelper helper = sheet.getDataValidationHelper();
        DataValidationConstraint constraint = helper.createExplicitListConstraint(options);
        DataValidation validation = helper.createValidation(
                constraint, new CellRangeAddressList(1, Math.max(lastRow, 1), col, col));
        validation.setSuppressDropDownArrow(true);
        validation.setShowErrorBox(true);
        sheet.addValidationData(validation);
    }

    private EvalRunConfig normalizeConfig(EvalRunCreateRequest request) {
        String strategy = request.getStrategy() == null || request.getStrategy().isBlank()
                ? "hybrid" : request.getStrategy();
        if (!STRATEGIES.contains(strategy)) {
            throw new BusinessException(400, "不支持的检索策略");
        }
        String rerankStage = request.getRerankStage() == null || request.getRerankStage().isBlank()
                ? "fuse_rerank" : request.getRerankStage();
        if (!RERANK_STAGES.contains(rerankStage)) {
            throw new BusinessException(400, "不支持的 rerankStage");
        }
        int topK = request.getTopK() == null ? 5 : request.getTopK();
        checkRange("topK", topK, 1, 50);
        int topN = request.getTopN() == null ? topK : request.getTopN();
        checkRange("topN", topN, 1, 50);
        int candidateMultiplier = request.getCandidateMultiplier() == null ? 3 : request.getCandidateMultiplier();
        checkRange("candidateMultiplier", candidateMultiplier, 1, 10);
        int maxCandidates = request.getMaxCandidates() == null ? 100 : request.getMaxCandidates();
        checkRange("maxCandidates", maxCandidates, 1, 500);
        if (request.getRerankMaxDocs() != null) {
            checkRange("rerankMaxDocs", request.getRerankMaxDocs(), 1, 25);
        }
        double threshold = request.getThreshold() == null ? 0.3 : request.getThreshold();
        if (threshold < 0 || threshold > 1) {
            throw new BusinessException(400, "threshold 必须在 0~1 之间");
        }
        double bm25Threshold = request.getBm25Threshold() == null ? 0.0 : request.getBm25Threshold();
        if (bm25Threshold < 0 || bm25Threshold > 1) {
            throw new BusinessException(400, "bm25Threshold 必须在 0~1 之间");
        }
        int rrfK = request.getRrfK() == null ? 60 : request.getRrfK();
        checkRange("rrfK", rrfK, 1, 1000);
        boolean enableRerank = Boolean.TRUE.equals(request.getEnableRerank());
        double rerankThreshold = request.getRerankThreshold() == null
                ? paramValueProvider.getDouble("rerank.minScore", thresholdsConfig.getReranker().getMinScore())
                : request.getRerankThreshold();
        if (enableRerank && (rerankThreshold < -100 || rerankThreshold > 100)) {
            throw new BusinessException(400, "rerankThreshold 非法（Cross-Encoder 原始 logits，通常 -20~20 之间）");
        }
        boolean enableRewrite = request.getEnableRewrite() == null
                ? paramValueProvider.getBoolean("queryRewrite.enabled", false)
                : request.getEnableRewrite();
        return EvalRunConfig.builder()
                .strategy(strategy)
                .topK(topK)
                .threshold(threshold)
                .bm25Threshold(bm25Threshold)
                .rrfK(rrfK)
                .enableRerank(enableRerank)
                .rerankStage(rerankStage)
                .rerankThreshold(rerankThreshold)
                .rerankMaxDocs(request.getRerankMaxDocs())
                .candidateMultiplier(candidateMultiplier)
                .maxCandidates(maxCandidates)
                .topN(topN)
                .enableRewrite(enableRewrite)
                .enableAnswerGeneration(Boolean.TRUE.equals(request.getEnableAnswerGeneration()))
                .enableRefusal(Boolean.TRUE.equals(request.getEnableRefusal()))
                .build();
    }

    private void ensureNoActiveRun() {
        Long count = runMapper.selectCount(new LambdaQueryWrapper<EvalRun>()
                .in(EvalRun::getState, "PENDING", "RUNNING"));
        if (count != null && count > 0) {
            throw activeRunError();
        }
    }

    private BusinessException activeRunError() {
        return new BusinessException(400, "已有评测正在运行，请等待完成或先取消");
    }

    private void markStartFailed(Long runId, String message) {
        EvalRun failed = new EvalRun();
        failed.setId(runId);
        failed.setState("FAILED");
        failed.setErrorMessage(message);
        failed.setFinishedAt(LocalDateTime.now());
        runMapper.updateById(failed);
    }

    private EvalDataset requireDataset(Long id) {
        EvalDataset dataset = datasetMapper.selectById(id);
        if (dataset == null || (dataset.getIsDeleted() != null && dataset.getIsDeleted() == 1)) {
            throw new BusinessException(400, "评测集不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), dataset.getKbId(), Role.VIEWER);
        return dataset;
    }

    private EvalRun requireRun(Long id) {
        EvalRun run = id == null ? null : runMapper.selectById(id);
        if (run == null) {
            throw new BusinessException(400, "评测运行不存在");
        }
        kbPermissionService.checkPermission(SecurityUtils.getCurrentUserId(), run.getKbId(), Role.VIEWER);
        return run;
    }

    private LambdaQueryWrapper<EvalRunCase> caseQuery(Long runId) {
        return new LambdaQueryWrapper<EvalRunCase>()
                .select(EvalRunCase::getId, EvalRunCase::getRunId, EvalRunCase::getCaseId,
                        EvalRunCase::getQuery, EvalRunCase::getTags, EvalRunCase::getRelevantDocumentIds,
                        EvalRunCase::getRelevantChunkIds, EvalRunCase::getHitLevel,
                        EvalRunCase::getSortOrder, EvalRunCase::getFirstHitRank, EvalRunCase::getHitAtK,
                        EvalRunCase::getRecallAt5, EvalRunCase::getNdcgAt10, EvalRunCase::getMrr,
                        EvalRunCase::getChunkFirstHitRank, EvalRunCase::getChunkHitAtK,
                        EvalRunCase::getChunkRecallAt5, EvalRunCase::getChunkNdcgAt10,
                        EvalRunCase::getChunkMrr,
                        EvalRunCase::getContentFirstHitRank, EvalRunCase::getContentHitAtK,
                        EvalRunCase::getContentRecallAt5, EvalRunCase::getContentNdcgAt10,
                        EvalRunCase::getContentMrr,
                        EvalRunCase::getTotalMs, EvalRunCase::getRewriteMs, EvalRunCase::getVectorMs,
                        EvalRunCase::getBm25Ms, EvalRunCase::getRerankMs,
                        EvalRunCase::getRewritePath, EvalRunCase::getRewrittenQuery,
                        EvalRunCase::getErrorMessage, EvalRunCase::getCreatedAt)
                .eq(EvalRunCase::getRunId, runId)
                .orderByAsc(EvalRunCase::getSortOrder)
                .orderByAsc(EvalRunCase::getId);
    }

    private List<EvalRunCase> listAllCases(Long runId, Boolean onlyMissed, Boolean onlyFailed, String tag) {
        LambdaQueryWrapper<EvalRunCase> wrapper = caseQuery(runId);
        if (Boolean.TRUE.equals(onlyFailed)) {
            wrapper.isNotNull(EvalRunCase::getErrorMessage);
        }
        if (Boolean.TRUE.equals(onlyMissed)) {
            wrapper.isNull(EvalRunCase::getFirstHitRank)
                    .isNull(EvalRunCase::getErrorMessage)
                    .ne(EvalRunCase::getHitLevel, "NEGATIVE");
        }
        addTagFilter(wrapper, tag);
        return runCaseMapper.selectList(wrapper);
    }

    private void addTagFilter(LambdaQueryWrapper<EvalRunCase> wrapper, String tag) {
        if (tag == null || tag.isBlank()) {
            return;
        }
        try {
            wrapper.apply("tags @> CAST({0} AS jsonb)", objectMapper.writeValueAsString(List.of(tag.trim())));
        } catch (Exception e) {
            throw new BusinessException(500, "标签筛选条件生成失败");
        }
    }

    private EvalRunVO toVO(EvalRun run, String datasetName, String kbName) {
        HitAt5 hit = resolveHitAt5(run.getMetricsSummary());
        return EvalRunVO.builder()
                .id(run.getId())
                .datasetId(run.getDatasetId())
                .datasetName(datasetName)
                .kbId(run.getKbId())
                .kbName(kbName)
                .name(run.getName())
                .state(run.getState())
                .progress(run.getProgress())
                .totalCases(run.getTotalCases())
                .hitRateAt5(hit.value())
                .hitRateLevel(hit.level())
                .avgMs(run.getAvgMs())
                .totalMs(run.getTotalMs())
                .isRelease(Boolean.TRUE.equals(run.getIsRelease()))
                .versionLabel(run.getVersionLabel())
                .createdBy(run.getCreatedByName())
                .startedAt(run.getStartedAt())
                .finishedAt(run.getFinishedAt())
                .createdAt(run.getCreatedAt())
                .build();
    }

    /**
     * 列表页 Hit@5 的主口径：<b>内容级（文本命中）优先</b>，其次切片级，最后回退文档级。
     *
     * <p>与详情页、基线对比页保持一致：文档级只要命中文档就算命中，对「证据段落有没有被排上来」
     * 不敏感，因此容易给出虚高的 100%。历史运行没有内容级数据时自动回退，不会显示为 0。</p>
     */
    private HitAt5 resolveHitAt5(EvalMetricsSummary summary) {
        if (summary == null) {
            return new HitAt5(null, null);
        }
        Double content = atK(summary.getContentHitRate(), "5");
        if (content != null) {
            return new HitAt5(content, "CONTENT");
        }
        Double chunk = atK(summary.getChunkHitRate(), "5");
        if (chunk != null) {
            return new HitAt5(chunk, "CHUNK");
        }
        return new HitAt5(atK(summary.getHitRate(), "5"), "DOCUMENT");
    }

    private Double atK(Map<String, Double> metrics, String k) {
        return metrics == null ? null : metrics.get(k);
    }

    private record HitAt5(Double value, String level) {
    }

    /**
     * 批量补齐列表页基线信息，避免逐行查询。
     *
     * <p>同时标记“该运行是否为基线”与“较默认基线的 Hit@5 差值”。</p>
     */
    private void enrichBaselineInfo(List<EvalRunVO> records) {
        if (records.isEmpty()) {
            return;
        }
        Set<Long> runIds = records.stream().map(EvalRunVO::getId).collect(Collectors.toSet());
        Set<Long> datasetIds = records.stream().map(EvalRunVO::getDatasetId)
                .filter(Objects::nonNull).collect(Collectors.toSet());

        List<EvalBaseline> ownBaselines = baselineMapper.selectList(new LambdaQueryWrapper<EvalBaseline>()
                .in(EvalBaseline::getRunId, runIds)
                .eq(EvalBaseline::getStatus, "ACTIVE"));
        Map<Long, EvalBaseline> baselineByRun = ownBaselines.stream()
                .collect(Collectors.toMap(EvalBaseline::getRunId, b -> b, (a, b) -> a));

        List<EvalBaseline> defaults = datasetIds.isEmpty() ? List.of()
                : baselineMapper.selectList(new LambdaQueryWrapper<EvalBaseline>()
                .in(EvalBaseline::getDatasetId, datasetIds)
                .eq(EvalBaseline::getStatus, "ACTIVE")
                .eq(EvalBaseline::getIsDefault, true));
        Map<Long, EvalBaseline> defaultByDataset = defaults.stream()
                .collect(Collectors.toMap(EvalBaseline::getDatasetId, b -> b, (a, b) -> a));

        Set<Long> defaultRunIds = defaults.stream().map(EvalBaseline::getRunId).collect(Collectors.toSet());
        Map<Long, EvalRun> defaultRuns = defaultRunIds.isEmpty() ? Map.of()
                : runMapper.selectBatchIds(defaultRunIds).stream()
                .collect(Collectors.toMap(EvalRun::getId, r -> r, (a, b) -> a));

        for (EvalRunVO vo : records) {
            EvalBaseline own = baselineByRun.get(vo.getId());
            if (own != null) {
                vo.setBaselineId(own.getId());
                vo.setBaselineName(own.getName());
            }
            EvalBaseline defaultBaseline = defaultByDataset.get(vo.getDatasetId());
            if (defaultBaseline == null) {
                continue;
            }
            vo.setIsDefaultBaseline(Objects.equals(defaultBaseline.getRunId(), vo.getId()));
            EvalRun defaultRun = defaultRuns.get(defaultBaseline.getRunId());
            if (defaultRun == null || vo.getHitRateAt5() == null) {
                continue;
            }
            // 基线差值只在同一口径下计算：内容级与文档级相减没有意义
            HitAt5 baseHit = resolveHitAt5(defaultRun.getMetricsSummary());
            if (baseHit.value() != null && Objects.equals(vo.getHitRateLevel(), baseHit.level())) {
                vo.setDeltaHitRateAt5(vo.getHitRateAt5() - baseHit.value());
            }
        }
    }

    private EvalRunDetailVO toDetail(EvalRun run, String datasetName, String kbName) {
        return EvalRunDetailVO.builder()
                .id(run.getId())
                .datasetId(run.getDatasetId())
                .datasetName(datasetName)
                .kbId(run.getKbId())
                .kbName(kbName)
                .name(run.getName())
                .state(run.getState())
                .progress(run.getProgress())
                .totalCases(run.getTotalCases())
                .successCount(run.getSuccessCount())
                .failedCount(run.getFailedCount())
                .configSnapshot(run.getConfigSnapshot())
                .paramSnapshot(run.getParamSnapshot())
                .metricsSummary(run.getMetricsSummary())
                .isRelease(Boolean.TRUE.equals(run.getIsRelease()))
                .versionLabel(run.getVersionLabel())
                .configHash(run.getConfigHash())
                .startedAt(run.getStartedAt())
                .finishedAt(run.getFinishedAt())
                .createdAt(run.getCreatedAt())
                .errorMessage(run.getErrorMessage())
                .build();
    }

    private EvalRunCaseVO toCaseVO(EvalRunCase c) {
        return EvalRunCaseVO.builder()
                .id(c.getId())
                .caseId(c.getCaseId())
                .query(c.getQuery())
                .tags(c.getTags())
                .relevantDocumentIds(c.getRelevantDocumentIds())
                .relevantChunkIds(c.getRelevantChunkIds())
                .hitLevel(c.getHitLevel())
                .hit(c.getFirstHitRank() != null)
                .firstHitRank(c.getFirstHitRank())
                .hitAtK(c.getHitAtK())
                .recallAt5(c.getRecallAt5())
                .ndcgAt10(c.getNdcgAt10())
                .mrr(c.getMrr())
                .chunkHit(c.getChunkFirstHitRank() != null)
                .chunkFirstHitRank(c.getChunkFirstHitRank())
                .chunkHitAtK(c.getChunkHitAtK())
                .chunkRecallAt5(c.getChunkRecallAt5())
                .chunkNdcgAt10(c.getChunkNdcgAt10())
                .chunkMrr(c.getChunkMrr())
                // 内容级为后加口径：旧运行 contentHitAtK 为空，返回 null 让前端显示「无数据」而不是判为未命中
                .contentHit(c.getContentHitAtK() == null ? null : c.getContentFirstHitRank() != null)
                .contentFirstHitRank(c.getContentFirstHitRank())
                .contentHitAtK(c.getContentHitAtK())
                .contentRecallAt5(c.getContentRecallAt5())
                .contentNdcgAt10(c.getContentNdcgAt10())
                .contentMrr(c.getContentMrr())
                .refused(c.getRefused())
                .refusalReason(c.getRefusalReason())
                .negative(EvalDatasetService.isNegativeCase(c.getTags()))
                .totalMs(c.getTotalMs())
                .rewriteMs(c.getRewriteMs())
                .vectorMs(c.getVectorMs())
                .bm25Ms(c.getBm25Ms())
                .rerankMs(c.getRerankMs())
                .rewritePath(c.getRewritePath())
                .rewrittenQuery(c.getRewrittenQuery())
                .errorMessage(c.getErrorMessage())
                .build();
    }

    private EvalRunCaseDetailVO toCaseDetail(EvalRunCase c) {
        return EvalRunCaseDetailVO.builder()
                .id(c.getId())
                .caseId(c.getCaseId())
                .query(c.getQuery())
                .tags(c.getTags())
                .relevantDocumentIds(c.getRelevantDocumentIds())
                .relevantChunkIds(c.getRelevantChunkIds())
                .hitLevel(c.getHitLevel())
                .hit(c.getFirstHitRank() != null)
                .firstHitRank(c.getFirstHitRank())
                .hitAtK(c.getHitAtK())
                .recallAt5(c.getRecallAt5())
                .ndcgAt10(c.getNdcgAt10())
                .mrr(c.getMrr())
                .chunkHit(c.getChunkFirstHitRank() != null)
                .chunkFirstHitRank(c.getChunkFirstHitRank())
                .chunkHitAtK(c.getChunkHitAtK())
                .chunkRecallAt5(c.getChunkRecallAt5())
                .chunkNdcgAt10(c.getChunkNdcgAt10())
                .chunkMrr(c.getChunkMrr())
                .contentHit(c.getContentHitAtK() == null ? null : c.getContentFirstHitRank() != null)
                .contentFirstHitRank(c.getContentFirstHitRank())
                .contentHitAtK(c.getContentHitAtK())
                .contentRecallAt5(c.getContentRecallAt5())
                .contentNdcgAt10(c.getContentNdcgAt10())
                .contentMrr(c.getContentMrr())
                .totalMs(c.getTotalMs())
                .rewriteMs(c.getRewriteMs())
                .vectorMs(c.getVectorMs())
                .bm25Ms(c.getBm25Ms())
                .rerankMs(c.getRerankMs())
                .rewritePath(c.getRewritePath())
                .rewrittenQuery(c.getRewrittenQuery())
                .errorMessage(c.getErrorMessage())
                .retrievedDocumentIds(c.getRetrievedDocumentIds())
                .retrievedScores(c.getRetrievedScores())
                .referenceAnswer(c.getReferenceAnswer())
                .generatedAnswer(c.getGeneratedAnswer())
                .refused(c.getRefused())
                .refusalReason(c.getRefusalReason())
                .negative(EvalDatasetService.isNegativeCase(c.getTags()))
                .resultSnapshot(c.getResultSnapshot())
                .build();
    }

    private Map<Long, String> datasetNames(List<EvalRun> runs) {
        Set<Long> ids = runs.stream().map(EvalRun::getDatasetId).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return datasetMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(EvalDataset::getId, EvalDataset::getName, (a, b) -> a));
    }

    private Map<Long, String> kbNames(List<EvalRun> runs) {
        Set<Long> ids = runs.stream().map(EvalRun::getKbId).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return kbMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(KnowledgeBase::getId, KnowledgeBase::getName, (a, b) -> a));
    }

    private String datasetName(Long id) {
        EvalDataset dataset = id == null ? null : datasetMapper.selectById(id);
        return dataset == null ? null : dataset.getName();
    }

    private String kbName(Long id) {
        KnowledgeBase kb = id == null ? null : kbMapper.selectById(id);
        return kb == null ? null : kb.getName();
    }

    private boolean isGlobalAdmin(Long userId) {
        User user = userId == null ? null : userMapper.selectById(userId);
        return user != null && "ADMIN".equals(user.getRole());
    }

    private List<String> parseStates(String state) {
        if (state == null || state.isBlank()) {
            return List.of();
        }
        List<String> states = Arrays.stream(state.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(String::toUpperCase)
                .distinct()
                .toList();
        if (states.stream().anyMatch(s -> !RUN_STATES.contains(s))) {
            throw new BusinessException(400, "state 包含非法状态");
        }
        return states;
    }

    private int normalizePage(Integer page) {
        int value = page == null ? 1 : page;
        if (value < 1) {
            throw new BusinessException(400, "page 必须大于等于 1");
        }
        return value;
    }

    private int normalizeSize(Integer size, int defaultValue) {
        int value = size == null ? defaultValue : size;
        if (value < 1 || value > 200) {
            throw new BusinessException(400, "size 必须在 1~200 之间");
        }
        return value;
    }

    private void checkRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new BusinessException(400, name + " 必须在 " + min + "~" + max + " 之间");
        }
    }

    private Map<String, Object> pageResult(long total, List<?> list) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("list", list);
        return result;
    }

    private Object hitAt(EvalRunCaseVO c, String k) {
        return c.getHitAtK() == null ? null : c.getHitAtK().get(k);
    }

    private String join(List<?> values) {
        if (values == null) {
            return "";
        }
        return values.stream().map(String::valueOf).collect(Collectors.joining("|"));
    }

    private void appendCsvRow(StringBuilder csv, Object... values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                csv.append(',');
            }
            csv.append(escapeCsv(values[i]));
        }
        csv.append("\r\n");
    }

    private String escapeCsv(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    private String errorMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName()
                : e.getMessage();
    }
}
