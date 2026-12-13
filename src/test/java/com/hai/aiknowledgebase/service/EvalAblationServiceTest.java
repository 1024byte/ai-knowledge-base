package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hai.aiknowledgebase.dto.eval.EvalAblationVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.EvalRunCase;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunCaseMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.ModelConfigMapper;
import com.hai.aiknowledgebase.mapper.TokenUsageLogMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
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

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EvalAblationServiceTest {

    @Mock
    private EvalRunMapper runMapper;
    @Mock
    private EvalRunCaseMapper runCaseMapper;
    @Mock
    private EvalDatasetMapper datasetMapper;
    @Mock
    private TokenUsageLogMapper tokenUsageLogMapper;
    @Mock
    private ModelConfigMapper modelConfigMapper;
    @Mock
    private KbPermissionService kbPermissionService;
    @Mock
    private ParamValueProvider paramValueProvider;

    @InjectMocks
    private EvalAblationService ablationService;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeAll
    static void initMybatisPlus() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, EvalRunCase.class);
        TableInfoHelper.initTableInfo(assistant, TokenUsageLog.class);
    }

    @BeforeEach
    void setUp() {
        securityUtils = mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        lenient().when(paramValueProvider.getInt(anyString(), anyInt()))
                .thenAnswer(invocation -> invocation.getArgument(1));
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    @Test
    void compareShouldIdentifySingleVariableStepsAndGlobalRerankModelConfound() {
        List<EvalRun> runs = List.of(
                run(48L, config("vector", false), 0.50),
                run(49L, config("vector", true), 0.60),
                run(50L, config("bm25", false), 0.55),
                run(51L, config("hybrid", false), 0.65),
                run(52L, config("hybrid", true), 0.70)
        );
        when(runMapper.selectBatchIds(any())).thenReturn(runs);
        EvalDataset dataset = new EvalDataset();
        dataset.setId(1L);
        dataset.setName("消融评测集");
        when(datasetMapper.selectById(1L)).thenReturn(dataset);
        when(tokenUsageLogMapper.selectList(any())).thenReturn(
                List.of(TokenUsageLog.builder().modelName("Qwen3-VL-Reranker-2B").build()),
                List.of(TokenUsageLog.builder().modelName("Qwen3-Reranker-0.6B").build()));
        when(runCaseMapper.selectList(any())).thenReturn(List.of());

        EvalAblationVO report = ablationService.compare(List.of(48L, 49L, 50L, 51L, 52L), 48L);

        assertThat(report.getRuns()).hasSize(5);
        assertThat(report.getTransitions()).hasSize(4);
        EvalAblationVO.Transition addRerank = report.getTransitions().get(0);
        assertThat(addRerank.getDescription()).isEqualTo("新增 Rerank");
        assertThat(addRerank.getClean()).isTrue();
        assertThat(addRerank.getConfigChanges()).hasSize(1);
        assertThat(addRerank.getMetricDeltas().get("hitRate@1")).isCloseTo(0.10, within(1e-9));
        assertThat(report.getTransitions().get(1).getClean()).isFalse();
        assertThat(report.getTransitions().get(3).getDescription()).isEqualTo("新增 Rerank");
        assertThat(report.getTransitions().get(3).getClean()).isTrue();
        assertThat(report.getRuns().get(1).getRerankModel()).isEqualTo("Qwen3-VL-Reranker-2B");
        assertThat(report.getRuns().get(4).getRerankModel()).isEqualTo("Qwen3-Reranker-0.6B");
        assertThat(report.getWarnings()).anyMatch(warning -> warning.contains("不同 Rerank 模型")
                && warning.contains("Run 49") && warning.contains("Run 52"));
        assertThat(report.getRuns().get(0).getMetrics().get("chunkHitRate@1").getNoisy()).isTrue();
    }

    private EvalRun run(Long id, EvalRunConfig config, double hitRateAt1) {
        LocalDateTime startedAt = LocalDateTime.of(2026, 12, 12, 0, 0).plusMinutes(id);
        return EvalRun.builder()
                .id(id).datasetId(1L).kbId(1L).name("Run " + id)
                .state("SUCCESS").totalCases(20).successCount(20)
                .configSnapshot(config).paramSnapshot(Map.of("model.rerank.id", "6"))
                .metricsSummary(EvalMetricsSummary.builder()
                        .hitRate(Map.of("1", hitRateAt1, "3", 0.8, "5", 0.9, "10", 1.0))
                        .chunkHitRate(Map.of("1", hitRateAt1, "3", 0.8, "5", 0.9, "10", 1.0))
                        .chunkMrr(hitRateAt1).chunkNdcg(Map.of("10", hitRateAt1))
                        .chunkAnnotatedCount(20).documentLevelCount(0)
                        .successCount(20).avgMs(100L).p50Ms(90L).p95Ms(150L).build())
                .createdAt(startedAt).startedAt(startedAt).finishedAt(startedAt.plusMinutes(1)).build();
    }

    private EvalRunConfig config(String strategy, boolean enableRerank) {
        return EvalRunConfig.builder()
                .strategy(strategy).topK(8).topN(8).threshold(0.7).rrfK(60)
                .enableRerank(enableRerank).rerankStage("fuse_rerank")
                .rerankMaxDocs(enableRerank ? 15 : null).rerankThreshold(-10D)
                .candidateMultiplier(3).maxCandidates(100)
                .enableRewrite(false).excludeKeywords(List.of()).build();
    }
}
