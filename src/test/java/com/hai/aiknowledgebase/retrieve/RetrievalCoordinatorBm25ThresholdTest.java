package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.config.ThresholdsConfig;
import com.hai.aiknowledgebase.model.Reranker;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("召回测试 BM25 独立阈值")
class RetrievalCoordinatorBm25ThresholdTest {

    @Mock
    private VectorRetriever vectorRetriever;
    @Mock
    private KeywordRetriever keywordRetriever;
    @Mock
    private RankFusion rankFusion;
    @Mock
    private ChunkIndexManager chunkIndexManager;
    @Mock
    private Reranker reranker;
    @Mock
    private ThresholdsConfig thresholdsConfig;
    @Mock
    private ParamValueProvider paramValueProvider;
    @Mock
    private RerankOrchestrator rerankOrchestrator;
    @Mock
    private ExecutorService retrievalVirtualExecutor;

    private RetrievalCoordinator coordinator;

    @BeforeEach
    void setUp() {
        coordinator = new RetrievalCoordinator(
                vectorRetriever, keywordRetriever, rankFusion, chunkIndexManager, reranker,
                thresholdsConfig, paramValueProvider, rerankOrchestrator, retrievalVirtualExecutor);
        when(keywordRetriever.keywordSearchRanked("query", 3, Set.of(1L), null))
                .thenReturn(List.of(result("第一条", 10), result("第二条", 5), result("第三条", 1)));
    }

    @Test
    @DisplayName("BM25 阈值默认为 0 时保留全部 TopK 候选")
    void shouldKeepAllCandidatesWhenBm25ThresholdIsZero() {
        RetrievalTrace trace = runBm25(0);

        assertThat(trace.getRawBm25Count()).isEqualTo(3);
        assertThat(trace.getBm25()).hasSize(3);
        assertThat(trace.getBm25()).extracting(RankedResult::getScore)
                .containsExactly(1.0, 0.5, 0.1);
        assertThat(trace.getBm25()).extracting(RankedResult::getBm25Score)
                .containsExactly(10.0, 5.0, 1.0);
    }

    @Test
    @DisplayName("BM25 阈值独立过滤并保留过滤前候选数")
    void shouldFilterBm25IndependentlyAndRetainRawCount() {
        RetrievalTrace trace = runBm25(0.4);

        assertThat(trace.getRawBm25Count()).isEqualTo(3);
        assertThat(trace.getBm25()).hasSize(2);
        assertThat(trace.getBm25()).extracting(RankedResult::getScore)
                .containsExactly(1.0, 0.5);
    }

    @Test
    @DisplayName("混合检索默认保留 BM25 候选并统计过滤前数量")
    void shouldKeepBm25CandidatesInHybridByDefault() {
        RetrievalTrace trace = run("hybrid", 0);

        assertThat(trace.getVector()).isEmpty();
        assertThat(trace.getRawBm25Count()).isEqualTo(3);
        assertThat(trace.getBm25()).hasSize(3);
    }

    private RetrievalTrace runBm25(double bm25Threshold) {
        return run("bm25", bm25Threshold);
    }

    private RetrievalTrace run(String strategy, double bm25Threshold) {
        return coordinator.retrieveWithTrace(
                "query", strategy, 3, 0.3, bm25Threshold, Set.of(1L), null,
                60, false, -4.5, null, 3, 100, 3, "fuse_rerank", 0);
    }

    private RankedResult result(String text, double score) {
        return new RankedResult(TextSegment.from(text), score);
    }
}
