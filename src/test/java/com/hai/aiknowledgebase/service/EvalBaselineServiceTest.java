package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.eval.EvalBaselineRequest;
import com.hai.aiknowledgebase.dto.eval.EvalBaselineVO;
import com.hai.aiknowledgebase.dto.eval.EvalMetricsSummary;
import com.hai.aiknowledgebase.dto.eval.EvalRunConfig;
import com.hai.aiknowledgebase.entity.EvalBaseline;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalBaselineMapper;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EvalBaselineServiceTest {

    @Mock
    private EvalBaselineMapper baselineMapper;
    @Mock
    private EvalRunMapper runMapper;
    @Mock
    private EvalDatasetMapper datasetMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private KbPermissionService kbPermissionService;

    @InjectMocks
    private EvalBaselineService baselineService;

    private MockedStatic<SecurityUtils> securityUtils;
    private EvalDataset dataset;

    @BeforeAll
    static void initMybatisPlus() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, EvalBaseline.class);
    }

    @BeforeEach
    void setUp() {
        securityUtils = mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        securityUtils.when(SecurityUtils::getCurrentUsername).thenReturn("tester");
        dataset = EvalDataset.builder()
                .id(1L)
                .kbId(2L)
                .name("测试集")
                .isDeleted(0)
                .build();
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    @Test
    void createShouldInsertAndClearOldDefault() {
        EvalRun run = successfulRun(10L, 1L);
        when(runMapper.selectById(10L)).thenReturn(run);
        when(baselineMapper.selectOne(any())).thenReturn(null);
        when(datasetMapper.selectById(1L)).thenReturn(dataset);

        EvalBaselineRequest request = new EvalBaselineRequest();
        request.setName("v1.2.0 基线");
        request.setRemark("发布前稳定版本");
        request.setTags(List.of("release"));
        request.setIsDefault(true);

        EvalBaselineVO result = baselineService.create(10L, request);

        assertThat(result.getName()).isEqualTo("v1.2.0 基线");
        assertThat(result.getIsDefault()).isTrue();
        assertThat(result.getTags()).containsExactly("release");

        ArgumentCaptor<EvalBaseline> captor = ArgumentCaptor.forClass(EvalBaseline.class);
        verify(baselineMapper).insert(captor.capture());
        assertThat(captor.getValue().getSource()).isEqualTo("MANUAL");
        assertThat(captor.getValue().getStatus()).isEqualTo("ACTIVE");
        verify(baselineMapper).update(any(), any());
    }

    @Test
    void createShouldBeIdempotentForSameRun() {
        EvalRun run = successfulRun(10L, 1L);
        EvalBaseline existing = EvalBaseline.builder()
                .id(5L)
                .datasetId(1L)
                .runId(10L)
                .name("已有基线")
                .status("ACTIVE")
                .isDefault(false)
                .build();
        when(runMapper.selectById(10L)).thenReturn(run);
        when(baselineMapper.selectOne(any())).thenReturn(existing);
        when(datasetMapper.selectById(1L)).thenReturn(dataset);

        EvalBaselineRequest request = new EvalBaselineRequest();
        request.setIsDefault(false);

        EvalBaselineVO result = baselineService.create(10L, request);

        assertThat(result.getId()).isEqualTo(5L);
        verify(baselineMapper, never()).insert(any(EvalBaseline.class));
        verify(baselineMapper, never()).update(any(), any());
    }

    @Test
    void archiveShouldSetStatusAndClearDefault() {
        EvalBaseline baseline = EvalBaseline.builder()
                .id(5L)
                .datasetId(1L)
                .runId(10L)
                .name("v1")
                .status("ACTIVE")
                .isDefault(true)
                .build();
        when(baselineMapper.selectById(5L)).thenReturn(baseline);
        when(datasetMapper.selectById(1L)).thenReturn(dataset);

        baselineService.archive(5L);

        ArgumentCaptor<EvalBaseline> captor = ArgumentCaptor.forClass(EvalBaseline.class);
        verify(baselineMapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("ARCHIVED");
        assertThat(captor.getValue().getIsDefault()).isFalse();
        assertThat(captor.getValue().getArchivedAt()).isNotNull();
    }

    @Test
    void deleteShouldRejectActiveBaseline() {
        EvalBaseline baseline = EvalBaseline.builder()
                .id(5L)
                .datasetId(1L)
                .runId(10L)
                .name("v1")
                .status("ACTIVE")
                .isDefault(false)
                .createdBy(1L)
                .build();
        when(baselineMapper.selectById(5L)).thenReturn(baseline);
        when(datasetMapper.selectById(1L)).thenReturn(dataset);

        assertThatThrownBy(() -> baselineService.delete(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅已归档基线可删除");
        verify(baselineMapper, never()).deleteById(anyLong());
    }

    @Test
    void deleteShouldAllowArchivedBaselineByCreator() {
        EvalBaseline baseline = EvalBaseline.builder()
                .id(5L)
                .datasetId(1L)
                .runId(10L)
                .name("v1")
                .status("ARCHIVED")
                .isDefault(false)
                .createdBy(1L)
                .build();
        when(baselineMapper.selectById(5L)).thenReturn(baseline);
        when(datasetMapper.selectById(1L)).thenReturn(dataset);

        baselineService.delete(5L);

        verify(baselineMapper).deleteById(5L);
    }

    private EvalRun successfulRun(Long id, Long datasetId) {
        EvalMetricsSummary summary = EvalMetricsSummary.builder()
                .hitRate(Map.of("5", 0.8))
                .mrr(0.7)
                .ndcg(Map.of("10", 0.7))
                .avgMs(1000L)
                .successCount(100)
                .failedCount(0)
                .build();
        return EvalRun.builder()
                .id(id)
                .datasetId(datasetId)
                .kbId(2L)
                .name("运行-" + id)
                .state("SUCCESS")
                .totalCases(100)
                .successCount(100)
                .configSnapshot(EvalRunConfig.builder().strategy("hybrid").build())
                .paramSnapshot(Map.of())
                .metricsSummary(summary)
                .hitRateAt5(0.8)
                .build();
    }
}
