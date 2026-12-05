package com.hai.aiknowledgebase.queryrewrite.corrector;

import com.hai.aiknowledgebase.config.ThresholdsConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FunnelCorrectorTest {

    @Mock
    private L1WordCheckerCorrector l1;

    @Mock
    private L2PinyinCorrector l2;

    private FunnelQueryCorrector funnel;

    @BeforeEach
    void setUp() {
        funnel = new FunnelQueryCorrector(l1, l2, new ThresholdsConfig());
        ReflectionTestUtils.setField(funnel, "l1TimeoutMs", 5000L);
        ReflectionTestUtils.setField(funnel, "l2TimeoutMs", 5000L);
    }

    @Test
    @DisplayName("L1 实际纠错且置信度达到阈值时直接采纳")
    void shouldReturnL1CorrectionAtThreshold() {
        when(l1.correct("向量化存诸"))
                .thenReturn(correction("向量化存诸", "向量化存储", 0.85));

        String result = funnel.correct("向量化存诸");

        assertThat(result).isEqualTo("向量化存储");
        verifyNoInteractions(l2);
    }

    @Test
    @DisplayName("L1 无修正时即使置信度为 1.0 也必须继续执行 L2")
    void shouldFallbackToL2WhenL1HasNoCorrection() {
        when(l1.correct("相量检索")).thenReturn(noCorrection("相量检索", 1.0));
        when(l2.correct("相量检索"))
                .thenReturn(correction("相量检索", "向量检索", 0.80));

        String result = funnel.correct("相量检索");

        assertThat(result).isEqualTo("向量检索");
        verify(l1).correct("相量检索");
        verify(l2).correct("相量检索");
    }

    @Test
    @DisplayName("L1 低置信度候选不得覆盖原查询并应继续执行 L2")
    void shouldFallbackToL2WhenL1CorrectionBelowThreshold() {
        when(l1.correct("相量检索"))
                .thenReturn(correction("相量检索", "错误候选", 0.84));
        when(l2.correct("相量检索"))
                .thenReturn(correction("相量检索", "向量检索", 0.80));

        String result = funnel.correct("相量检索");

        assertThat(result).isEqualTo("向量检索");
        verify(l2).correct("相量检索");
    }

    @Test
    @DisplayName("L1/L2 均低于阈值时保留原始查询")
    void shouldReturnOriginalWhenOnlyLowConfidenceCorrections() {
        when(l1.correct("相量检索"))
                .thenReturn(correction("相量检索", "L1候选", 0.50));
        when(l2.correct("相量检索"))
                .thenReturn(correction("相量检索", "L2候选", 0.79));

        String result = funnel.correct("相量检索");

        assertThat(result).isEqualTo("相量检索");
    }

    @Test
    @DisplayName("两层均无修正时返回原始查询")
    void shouldReturnOriginalWhenNeitherLayerCorrects() {
        when(l1.correct("向量检索")).thenReturn(noCorrection("向量检索", 1.0));
        when(l2.correct("向量检索")).thenReturn(noCorrection("向量检索", 1.0));

        String result = funnel.correct("向量检索");

        assertThat(result).isEqualTo("向量检索");
        verify(l2).correct("向量检索");
    }

    @Test
    @DisplayName("L1 执行失败时仍应尝试 L2")
    void shouldTryL2WhenL1Fails() {
        when(l1.correct("向量检索")).thenReturn(null);
        when(l2.correct("向量检索")).thenReturn(noCorrection("向量检索", 0.50));

        String result = funnel.correct("向量检索");

        assertThat(result).isEqualTo("向量检索");
        verify(l2).correct("向量检索");
    }

    @Test
    @DisplayName("空查询不调用纠错层")
    void shouldSkipLayersForEmptyQuery() {
        assertThat(funnel.correct(null)).isEmpty();
        assertThat(funnel.correct("   ")).isEqualTo("   ");
        verifyNoInteractions(l1, l2);
    }

    private static CorrectionResult correction(String original, String corrected, double confidence) {
        return CorrectionResult.builder()
                .originalQuery(original)
                .correctedQuery(corrected)
                .confidence(confidence)
                .corrected(true)
                .build();
    }

    private static CorrectionResult noCorrection(String query, double confidence) {
        return CorrectionResult.builder()
                .originalQuery(query)
                .correctedQuery(query)
                .confidence(confidence)
                .corrected(false)
                .build();
    }
}
