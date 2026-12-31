package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.annotation.KbResource;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.eval.EvalAblationVO;
import com.hai.aiknowledgebase.dto.eval.EvalBaselineRequest;
import com.hai.aiknowledgebase.dto.eval.EvalBaselineVO;
import com.hai.aiknowledgebase.dto.eval.EvalCaseRequest;
import com.hai.aiknowledgebase.dto.eval.EvalCaseReviewRequest;
import com.hai.aiknowledgebase.dto.eval.EvalComparisonVO;
import com.hai.aiknowledgebase.dto.eval.EvalDatasetVO;
import com.hai.aiknowledgebase.dto.eval.EvalReferenceDraftRequest;
import com.hai.aiknowledgebase.dto.eval.EvalReferenceDraftVO;
import com.hai.aiknowledgebase.dto.eval.EvalQueryDraftRequest;
import com.hai.aiknowledgebase.dto.eval.EvalQueryDraftVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunCaseDetailVO;
import com.hai.aiknowledgebase.dto.eval.EvalRunCreateRequest;
import com.hai.aiknowledgebase.dto.eval.EvalRunDetailVO;
import com.hai.aiknowledgebase.dto.eval.EvalTrendVO;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.service.EvalAblationService;
import com.hai.aiknowledgebase.service.EvalBaselineService;
import com.hai.aiknowledgebase.service.EvalComparisonService;
import com.hai.aiknowledgebase.service.EvalDatasetService;
import com.hai.aiknowledgebase.service.EvalRunService;
import com.hai.aiknowledgebase.service.EvalTrendService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 检索评测集、Case 与运行接口。 */
@RestController
@RequestMapping("/api/evaluation")
@RequiredArgsConstructor
public class EvaluationController {

    private final EvalDatasetService datasetService;
    private final EvalRunService runService;
    private final EvalBaselineService baselineService;
    private final EvalComparisonService comparisonService;
    private final EvalAblationService ablationService;
    private final EvalTrendService trendService;

    @GetMapping("/datasets")
    public Result<List<EvalDatasetVO>> datasets(@RequestParam(required = false) Long kbId,
                                                @RequestParam(required = false) String keyword) {
        return Result.success(datasetService.list(kbId, keyword));
    }

    @GetMapping("/datasets/{id}")
    public Result<EvalDatasetVO.Detail> dataset(@PathVariable Long id) {
        return Result.success(datasetService.detail(id));
    }

    @RequireKbRole(Role.EDITOR)
    @PostMapping("/datasets")
    public Result<Map<String, Long>> createDataset(@RequestBody DatasetRequest request) {
        return Result.success(Map.of("id", datasetService.create(
                request.kbId(), request.name(), request.description())));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PutMapping("/datasets/{id}")
    public Result<Void> updateDataset(@PathVariable Long id, @RequestBody DatasetRequest request) {
        datasetService.update(id, request.name(), request.description());
        return Result.success();
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @DeleteMapping("/datasets/{id}")
    public Result<Void> deleteDataset(@PathVariable Long id) {
        datasetService.delete(id);
        return Result.success();
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases")
    public Result<Map<String, Long>> addCase(@PathVariable Long id, @RequestBody EvalCaseRequest request) {
        return Result.success(Map.of("id", datasetService.addCase(id, request)));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases/batch")
    public Result<Map<String, Object>> addCases(@PathVariable Long id,
                                                @RequestBody EvalCaseRequest.Batch request) {
        return Result.success(datasetService.addCasesBatch(id, request.getCases()));
    }

    /**
     * 提交「从文档片段自动生成评测 Case」任务。
     *
     * <p>生成需要多次调用 LLM，耗时远超 HTTP 超时，因此接口只返回 taskId，
     * 前端通过 {@code GET /generate-tasks/{taskId}} 轮询进度。</p>
     *
     * @param datasetId 目标评测集
     * @param request   documentIds 可选（空=用该 KB 下全部已切片文档）；
     *                  chunksPerDoc 默认 5（范围 1~20）；
     *                  questionsPerChunk 默认 2（范围 1~3）；
     *                  answerPolicy 可选（标准答案保留策略）
     */
    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases/generate")
    public Result<Map<String, Object>> generateCases(@PathVariable Long id,
                                                     @RequestBody GenerateRequest request) {
        AnswerPolicy policy = request.answerPolicy();
        return Result.success(datasetService.startGenerate(
                id, request.documentIds(), request.chunksPerDoc(), request.questionsPerChunk(),
                policy == null ? null : policy.mode(),
                policy == null ? null : policy.ratio()));
    }

    @GetMapping("/generate-tasks/{taskId}")
    public Result<Map<String, Object>> generateTask(@PathVariable Long taskId) {
        return Result.success(datasetService.generateTask(taskId));
    }

    @PostMapping("/generate-tasks/{taskId}/cancel")
    public Result<Void> cancelGenerateTask(@PathVariable Long taskId) {
        datasetService.cancelGenerateTask(taskId);
        return Result.success();
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases/reference-draft")
    public Result<EvalReferenceDraftVO> referenceDraft(@PathVariable Long id,
                                                       @RequestBody EvalReferenceDraftRequest request) {
        return Result.success(datasetService.generateReferenceDraft(id, request));
    }

    /** 依据所选证据切片反推问题草稿：只返回文本，不落库。 */
    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases/query-draft")
    public Result<EvalQueryDraftVO> queryDraft(@PathVariable Long id,
                                               @RequestBody EvalQueryDraftRequest request) {
        return Result.success(datasetService.generateQueryDraft(id, request));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PutMapping("/datasets/{id}/cases/{caseId}")
    public Result<Void> updateCase(@PathVariable Long id, @PathVariable Long caseId,
                                   @RequestBody EvalCaseRequest request) {
        datasetService.updateCase(id, caseId, request);
        return Result.success();
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @DeleteMapping("/datasets/{id}/cases/{caseId}")
    public Result<Void> deleteCase(@PathVariable Long id, @PathVariable Long caseId) {
        datasetService.deleteCase(id, caseId);
        return Result.success();
    }

    /** 批量确认 Case：确认后才参与正式跑批。 */
    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/cases/review")
    public Result<Map<String, Object>> reviewCases(@PathVariable Long id,
                                                   @RequestBody EvalCaseReviewRequest request) {
        return Result.success(Map.of("reviewed", datasetService.reviewCases(id, request.getCaseIds())));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET)
    @PostMapping("/datasets/{id}/import")
    public Result<Map<String, Object>> importCases(@PathVariable Long id,
                                                   @RequestParam("file") MultipartFile file) {
        return Result.success(datasetService.importCases(id, file));
    }

    @GetMapping("/datasets/{id}/export")
    public ResponseEntity<String> exportDataset(@PathVariable Long id) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=evaluation-dataset-" + id + ".json")
                .body(datasetService.exportDataset(id));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.DATASET, idParam = "datasetId")
    @PostMapping("/runs")
    public Result<Map<String, Long>> createRun(@RequestBody EvalRunCreateRequest request) {
        return Result.success(Map.of("id", runService.create(request)));
    }

    @GetMapping("/runs")
    public Result<Map<String, Object>> runs(@RequestParam(required = false) Long datasetId,
                                            @RequestParam(required = false) Long kbId,
                                            @RequestParam(required = false) String state,
                                            @RequestParam(required = false)
                                            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startAt,
                                            @RequestParam(required = false)
                                            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endAt,
                                            @RequestParam(required = false) Integer page,
                                            @RequestParam(required = false) Integer size) {
        return Result.success(runService.list(datasetId, kbId, state, startAt, endAt, page, size));
    }

    @GetMapping("/runs/{id}")
    public Result<EvalRunDetailVO> run(@PathVariable Long id) {
        return Result.success(runService.detail(id));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.RUN)
    @PostMapping("/runs/{id}/cancel")
    public Result<Void> cancelRun(@PathVariable Long id) {
        runService.cancel(id);
        return Result.success();
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.RUN)
    @PostMapping("/runs/{id}/baseline")
    public Result<EvalBaselineVO> createBaseline(@PathVariable Long id,
                                                 @RequestBody EvalBaselineRequest request) {
        return Result.success(baselineService.create(id, request));
    }

    @GetMapping("/datasets/{id}/baselines")
    public Result<List<EvalBaselineVO>> baselines(@PathVariable Long id,
                                                  @RequestParam(required = false) String status) {
        return Result.success(baselineService.list(id, status));
    }

    @PutMapping("/baselines/{id}")
    public Result<EvalBaselineVO> updateBaseline(@PathVariable Long id,
                                                 @RequestBody EvalBaselineRequest request) {
        return Result.success(baselineService.update(id, request));
    }

    @PostMapping("/baselines/{id}/archive")
    public Result<Void> archiveBaseline(@PathVariable Long id) {
        baselineService.archive(id);
        return Result.success();
    }

    @PostMapping("/baselines/{id}/restore")
    public Result<Void> restoreBaseline(@PathVariable Long id) {
        baselineService.restore(id);
        return Result.success();
    }

    @DeleteMapping("/baselines/{id}")
    public Result<Void> deleteBaseline(@PathVariable Long id) {
        baselineService.delete(id);
        return Result.success();
    }

    @GetMapping("/runs/{id}/compare")
    public Result<EvalComparisonVO> compareRun(@PathVariable Long id,
                                               @RequestParam(required = false) Long baselineId) {
        return Result.success(comparisonService.compare(id, baselineId));
    }

    @PostMapping("/runs/ablation-compare")
    public Result<EvalAblationVO> compareAblation(@RequestBody AblationRequest request) {
        return Result.success(ablationService.compare(request.runIds(), request.baselineRunId()));
    }

    @GetMapping("/datasets/{id}/trend")
    public Result<EvalTrendVO> trend(@PathVariable Long id,
                                     @RequestParam(required = false) Integer limit,
                                     @RequestParam(required = false) String metrics,
                                     @RequestParam(required = false) String configHash) {
        return Result.success(trendService.trend(id, limit, metrics, configHash));
    }

    @RequireKbRole(value = Role.EDITOR, resource = KbResource.RUN)
    @DeleteMapping("/runs/{id}")
    public Result<Void> deleteRun(@PathVariable Long id) {
        runService.delete(id);
        return Result.success();
    }

    @GetMapping("/runs/{id}/cases")
    public Result<Map<String, Object>> runCases(@PathVariable Long id,
                                                @RequestParam(required = false) Integer page,
                                                @RequestParam(required = false) Integer size,
                                                @RequestParam(required = false) Boolean onlyMissed,
                                                @RequestParam(required = false) Boolean onlyFailed,
                                                @RequestParam(required = false) String tag) {
        return Result.success(runService.cases(id, page, size, onlyMissed, onlyFailed, tag));
    }

    @GetMapping("/runs/{id}/cases/{caseId}")
    public Result<EvalRunCaseDetailVO> runCase(@PathVariable Long id, @PathVariable Long caseId) {
        return Result.success(runService.caseDetail(id, caseId));
    }

    @GetMapping("/runs/{id}/export")
    public ResponseEntity<byte[]> exportRun(@PathVariable Long id,
                                            @RequestParam(defaultValue = "json") String format,
                                            @RequestParam(required = false) Integer topN) {
        String normalized = format.toLowerCase();
        byte[] content;
        MediaType mediaType;
        String extension;
        if ("json".equals(normalized)) {
            content = runService.exportJson(id).getBytes(StandardCharsets.UTF_8);
            mediaType = MediaType.APPLICATION_JSON;
            extension = "json";
        } else if ("csv".equals(normalized)) {
            content = runService.exportCsv(id);
            mediaType = new MediaType("text", "csv", StandardCharsets.UTF_8);
            extension = "csv";
        } else if ("review".equals(normalized) || "xlsx".equals(normalized)) {
            // 人工评分底稿：含空白评分列与评分标准说明的双 Sheet Excel
            content = runService.exportReviewXlsx(id, topN);
            mediaType = MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            extension = "xlsx";
        } else {
            throw new BusinessException(400, "format 仅支持 json、csv 或 review");
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=evaluation-run-" + id + "." + extension)
                .body(content);
    }

    /** 多 Run 消融对比请求；baselineRunId 为空时使用最早运行的 Run。 */
    public record AblationRequest(List<Long> runIds, Long baselineRunId) {
    }

    /** 创建与修改评测集共用的请求体；修改时忽略 kbId。 */
    public record DatasetRequest(Long kbId, String name, String description) {
    }

    /** 从文档片段自动生成 Case 的请求体。 */
    public record GenerateRequest(
            java.util.List<Long> documentIds,
            Integer chunksPerDoc,
            Integer questionsPerChunk,
            AnswerPolicy answerPolicy
    ) {
    }

    /** 标准答案策略：ALL / RATIO / NONE。 */
    public record AnswerPolicy(String mode, Double ratio) {
    }
}
