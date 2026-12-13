package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.eval.EvalComparisonVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricDiffVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EvalComparisonServiceTest {

    @Mock
    private EvalRunMapper runMapper;
    @Mock
    private EvalRunCaseMapper runCaseMapper;
    @Mock
    private EvalBaselineMapper baselineMapper;
    @Mock
    private KbPermissionService kbPermissionService;
    @Mock
    private ParamValueProvider paramValueProvider;

    @InjectMocks
    private EvalComparisonService comparisonService;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeAll
    static void initMybatisPlus() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, EvalBaseline.class);
        TableInfoHelper.initTableInfo(assistant, EvalRunCase.class);
    }

    @BeforeEach
    void setUp() {
        securityUtils = mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        lenient().when(paramValueProvider.getDouble(anyString(), anyDouble()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        lenient().when(paramValueProvider.getInt(anyString(), anyInt()))
                .thenAnswer(invocation -> invocation.getArgument(1));
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    @Test
    void compareShouldMarkDegradedAndCriticalRegression() {
        EvalRun current = run(10L, 1L, summary(0.70, 0.69, 0.66, 0.70, 1320), 100);
        EvalRun baselineRun = run(20L, 1L, summary(0.82, 0.71, 0.68, 0.72, 1180), 100);
        EvalBaseline baseline = baseline(5L, 1L, 20L);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline);
        when(runCaseMapper.selectList(any()))
                .thenReturn(currentCases(), baselineCases());

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getComparable()).isTrue();
        assertThat(result.getVerdict()).isEqualTo("DEGRADED");
        assertThat(result.getHasCriticalRegression()).isTrue();
        assertThat(result.getPriorities()).isNotEmpty();
        assertThat(result.getPriorities().get(0).getMetric()).isEqualTo("hitRate@5");
        assertThat(result.getCaseDiff().getImproved()).isEqualTo(1);
        assertThat(result.getCaseDiff().getRegressed()).isEqualTo(1);
        assertThat(result.getCaseDiff().getAdded()).isEqualTo(1);
        assertThat(result.getCaseDiff().getMissing()).isEqualTo(1);
        assertThat(result.getCaseDiff().getUnchanged()).isEqualTo(1);
    }

    @Test
    void compareShouldReturnNoBaselineWhenDatasetHasNoDefault() {
        EvalRun current = run(10L, 1L, summary(0.8, 0.7, 0.7, 0.7, 1000), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(baselineMapper.selectOne(any())).thenReturn(null);

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getComparable()).isFalse();
        assertThat(result.getReason()).isEqualTo("NO_DEFAULT_BASELINE");
        assertThat(result.getWarnings()).isNotEmpty();
    }

    @Test
    void compareShouldUseNullChangeRateWhenBaselineIsZero() {
        EvalRun current = run(10L, 1L, summary(0.5, 0.5, 0.5, 0.5, 1000), 100);
        EvalRun baselineRun = run(20L, 1L, summary(0.0, 0.0, 0.0, 0.0, 1000), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any())).thenReturn(List.of(), List.of());

        EvalComparisonVO result = comparisonService.compare(10L, null);
        EvalMetricDiffVO hitRate = result.getMetrics().stream()
                .filter(metric -> "hitRate@5".equals(metric.getKey()))
                .findFirst()
                .orElseThrow();

        assertThat(hitRate.getChangeRate()).isNull();
        assertThat(hitRate.getDirection()).isEqualTo("UP");
        assertThat(hitRate.getAnomaly()).isTrue();
        assertThat(result.getVerdict()).isEqualTo("IMPROVED");
    }

    @Test
    void compareShouldCountAverageLatencyInVerdict() {
        EvalRun current = run(10L, 1L, latencySummary(0.8, 43, 74), 100);
        EvalRun baselineRun = run(20L, 1L, latencySummary(0.8, 61, 74), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any())).thenReturn(List.of(), List.of());

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getScore()).isGreaterThan(0.01);
        assertThat(result.getVerdict()).isEqualTo("IMPROVED");
    }

    @Test
    void compareShouldWarnWhenSampleTooSmall() {
        EvalRun current = run(10L, 1L, summary(0.8, 0.7, 0.7, 0.7, 1000), 10);
        EvalRun baselineRun = run(20L, 1L, summary(0.8, 0.7, 0.7, 0.7, 1000), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any())).thenReturn(List.of(), List.of());

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getConfidence()).isEqualTo("LOW");
        assertThat(result.getWarnings()).anyMatch(warning -> warning.contains("样本"));
    }

    @Test
    void compareShouldRejectCrossDatasetComparison() {
        EvalRun current = run(10L, 1L, summary(0.8, 0.7, 0.7, 0.7, 1000), 100);
        EvalRun baselineRun = run(20L, 2L, summary(0.8, 0.7, 0.7, 0.7, 1000), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));

        assertThatThrownBy(() -> comparisonService.compare(10L, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("同评测集");
    }

    @Test
    void compareShouldPreferChunkLevelWhenBothRunsAnnotated() {
        EvalRun current = run(10L, 1L, chunkSummary(0.90, 0.60, 0.55, 100, 0), 100);
        EvalRun baselineRun = run(20L, 1L, chunkSummary(0.90, 0.80, 0.75, 100, 0), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any())).thenReturn(List.of(), List.of());

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getMetricLevel()).isEqualTo("CHUNK");
        assertThat(result.getSampleSize()).isEqualTo(100);
        assertThat(result.getChunkCoverage()).isEqualTo(1.0);
        assertThat(result.getVerdict()).isEqualTo("DEGRADED");

        EvalMetricDiffVO hitRate = metricOf(result.getMetrics(), "hitRate@5");
        assertThat(hitRate.getCurrent()).isEqualTo(0.60);
        assertThat(hitRate.getBaseline()).isEqualTo(0.80);
        assertThat(hitRate.getLevel()).isEqualTo("CHUNK");

        // 文档级对照与主表口径不同：文档级两侧都是 0.90，说明是段落排序问题而非召回缺失
        EvalMetricDiffVO documentHitRate = metricOf(result.getDocumentMetrics(), "hitRate@5");
        assertThat(documentHitRate.getLevel()).isEqualTo("DOCUMENT");
        assertThat(documentHitRate.getCurrent()).isEqualTo(0.90);
        assertThat(documentHitRate.getDiff()).isZero();
        assertThat(result.getPriorities().get(0).getReason()).contains("精排");
    }

    @Test
    void compareShouldFallBackToDocumentLevelWhenBaselineLacksChunkLabels() {
        EvalRun current = run(10L, 1L, chunkSummary(0.80, 0.60, 0.55, 100, 0), 100);
        EvalRun baselineRun = run(20L, 1L, summary(0.80, 0.70, 0.70, 0.70, 1000), 100);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any())).thenReturn(List.of(), List.of());

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getMetricLevel()).isEqualTo("DOCUMENT");
        assertThat(result.getDocumentMetrics()).isEmpty();
        assertThat(result.getWarnings())
                .anyMatch(warning -> warning.contains("口径不一致"));
        // 退回文档级后取文档级值，不能拿切片级值去和文档级基线比
        assertThat(metricOf(result.getMetrics(), "hitRate@5").getCurrent()).isEqualTo(0.80);
    }

    @Test
    void compareShouldUseChunkHitRankInCaseDiff() {
        EvalRun current = run(10L, 1L, chunkSummary(0.90, 0.60, 0.55, 2, 0), 2);
        EvalRun baselineRun = run(20L, 1L, chunkSummary(0.90, 0.80, 0.75, 2, 0), 2);
        when(runMapper.selectById(10L)).thenReturn(current);
        when(runMapper.selectById(20L)).thenReturn(baselineRun);
        when(baselineMapper.selectOne(any())).thenReturn(baseline(5L, 1L, 20L));
        when(runCaseMapper.selectList(any()))
                .thenReturn(List.of(chunkCaseRow(1L, 1, null)),
                        List.of(chunkCaseRow(1L, 1, 3)));

        EvalComparisonVO result = comparisonService.compare(10L, null);

        assertThat(result.getCaseDiff().getRegressed()).isEqualTo(1);
        assertThat(result.getCaseDiff().getRegressedCases().get(0).getBaselineRank()).isEqualTo(3);
        assertThat(result.getCaseDiff().getRegressedCases().get(0).getCurrentRank()).isNull();
    }

    private EvalMetricDiffVO metricOf(List<EvalMetricDiffVO> metrics, String key) {
        return metrics.stream()
                .filter(metric -> key.equals(metric.getKey()))
                .findFirst()
                .orElseThrow();
    }

    private EvalRunCase chunkCaseRow(Long caseId, Integer documentRank, Integer chunkRank) {
        return EvalRunCase.builder()
                .caseId(caseId)
                .query("query-" + caseId)
                .hitLevel("CHUNK")
                .firstHitRank(documentRank)
                .chunkFirstHitRank(chunkRank)
                .build();
    }

    private EvalMetricsSummary chunkSummary(double documentHit5, double chunkHit5, double chunkMrr,
                                            int chunkCount, int documentLevelCount) {
        return EvalMetricsSummary.builder()
                .hitRate(Map.of("1", documentHit5, "3", documentHit5, "5", documentHit5, "10", documentHit5))
                .recall(Map.of("5", documentHit5, "10", documentHit5))
                .precision(Map.of("5", documentHit5, "10", documentHit5))
                .mrr(documentHit5)
                .ndcg(Map.of("10", documentHit5))
                .chunkHitRate(Map.of("1", chunkHit5, "3", chunkHit5, "5", chunkHit5, "10", chunkHit5))
                .chunkRecall(Map.of("5", chunkHit5, "10", chunkHit5))
                .chunkPrecision(Map.of("5", chunkHit5, "10", chunkHit5))
                .chunkMrr(chunkMrr)
                .chunkNdcg(Map.of("10", chunkHit5))
                .chunkAnnotatedCount(chunkCount)
                .documentLevelCount(documentLevelCount)
                .avgMs(1000L)
                .p50Ms(1000L)
                .p95Ms(1000L)
                .rewriteAppliedRate(0.0)
                .rewriteEffectiveRate(0.0)
                .rewriteFallbackRate(0.0)
                .successCount(chunkCount + documentLevelCount)
                .failedCount(0)
                .build();
    }

    private EvalRun run(Long id, Long datasetId, EvalMetricsSummary summary, int successCount) {
        return EvalRun.builder()
                .id(id)
                .datasetId(datasetId)
                .kbId(2L)
                .name("run-" + id)
                .state("SUCCESS")
                .totalCases(successCount)
                .successCount(successCount)
                .configSnapshot(sameConfig())
                .paramSnapshot(Map.of())
                .metricsSummary(summary)
                .hitRateAt5(summary.getHitRate().get("5"))
                .build();
    }

    private EvalBaseline baseline(Long id, Long datasetId, Long runId) {
        return EvalBaseline.builder()
                .id(id)
                .datasetId(datasetId)
                .runId(runId)
                .name("v1 基线")
                .status("ACTIVE")
                .isDefault(true)
                .build();
    }

    private EvalRunConfig sameConfig() {
        return EvalRunConfig.builder()
                .strategy("hybrid")
                .topK(10)
                .threshold(0.3)
                .rrfK(60)
                .enableRerank(true)
                .rerankStage("fuse_rerank")
                .rerankThreshold(-4.5)
                .rerankMaxDocs(30)
                .candidateMultiplier(3)
                .maxCandidates(100)
                .topN(10)
                .enableRewrite(false)
                .excludeKeywords(List.of())
                .build();
    }

    private EvalMetricsSummary summary(double hit5, double mrr, double ndcg10,
                                       double recall5, long p95) {
        return EvalMetricsSummary.builder()
                .hitRate(Map.of("1", hit5, "3", hit5, "5", hit5, "10", hit5))
                .recall(Map.of("5", recall5, "10", recall5))
                .precision(Map.of("5", recall5, "10", recall5))
                .mrr(mrr)
                .ndcg(Map.of("10", ndcg10))
                .avgMs(p95)
                .p50Ms(p95)
                .p95Ms(p95)
                .rewriteAppliedRate(0.1)
                .rewriteEffectiveRate(0.08)
                .rewriteFallbackRate(0.01)
                .successCount(100)
                .failedCount(0)
                .build();
    }

    private EvalMetricsSummary latencySummary(double quality, long avgMs, long p95Ms) {
        return EvalMetricsSummary.builder()
                .hitRate(Map.of("1", quality, "3", quality, "5", quality, "10", quality))
                .recall(Map.of("5", quality, "10", quality))
                .precision(Map.of("5", quality, "10", quality))
                .mrr(quality)
                .ndcg(Map.of("10", quality))
                .avgMs(avgMs)
                .p50Ms(avgMs)
                .p95Ms(p95Ms)
                .rewriteAppliedRate(0.0)
                .rewriteEffectiveRate(0.0)
                .rewriteFallbackRate(0.0)
                .successCount(100)
                .failedCount(0)
                .build();
    }

    private List<EvalRunCase> currentCases() {
        return List.of(
                caseRow(1L, 3),
                caseRow(2L, null),
                caseRow(3L, 2),
                caseRow(4L, 1)
        );
    }

    private List<EvalRunCase> baselineCases() {
        return List.of(
                caseRow(1L, 1),
                caseRow(2L, 2),
                caseRow(3L, null),
                caseRow(5L, 1)
        );
    }

    private EvalRunCase caseRow(Long caseId, Integer firstHitRank) {
        return EvalRunCase.builder()
                .caseId(caseId)
                .query("query-" + caseId)
                .firstHitRank(firstHitRank)
                .build();
    }
}
