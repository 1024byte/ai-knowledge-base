package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.config.ThresholdsConfig;
import com.hai.aiknowledgebase.dto.QueryRewriteResult;
import com.hai.aiknowledgebase.dto.RewritePath;
import com.hai.aiknowledgebase.model.ChatModelProvider;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import com.hai.aiknowledgebase.service.PromptValueProvider;
import com.hai.aiknowledgebase.service.TokenUsageRecorder;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LlmQueryRewriterTest {

    @Mock
    private QueryClassifier classifier;
    @Mock
    private EmbeddingModel embeddingModel;
    @Mock
    private ThreadPoolTaskExecutor rewriteTaskExecutor;
    @Mock
    private ThresholdsConfig thresholdsConfig;
    @Mock
    private ParamValueProvider paramValueProvider;
    @Mock
    private ChatModelProvider chatModelProvider;
    @Mock
    private PromptValueProvider promptValueProvider;
    @Mock
    private TokenUsageRecorder tokenUsageRecorder;

    private LlmQueryRewriter rewriter;

    @BeforeEach
    void setUp() {
        rewriter = new LlmQueryRewriter(
                classifier, embeddingModel, rewriteTaskExecutor, thresholdsConfig,
                paramValueProvider, promptValueProvider, chatModelProvider, tokenUsageRecorder);
    }

    @Test
    @DisplayName("子查询数量超限时不再把多个片段用 | 拼回主查询")
    void parseSubQueries_exceedsLimit_doesNotContainPipe() throws Exception {
        when(paramValueProvider.getInt("queryRewrite.maxSubQueries", 3)).thenReturn(2);
        Method method = LlmQueryRewriter.class.getDeclaredMethod(
                "parseSubQueries", String.class);
        method.setAccessible(true);

        Object result = method.invoke(rewriter, "A的特点 | B的特点 | C的特点 | A和B和C的区别");

        Field mainField = result.getClass().getDeclaredField("mainQuery");
        mainField.setAccessible(true);
        String mainQuery = (String) mainField.get(result);

        assertThat(mainQuery).doesNotContain("|");
    }

    @Test
    @DisplayName("LLM 回退结果应标记 LLM_FALLBACK 并携带原因")
    void fallback_marksLlmFallbackWithReason() throws Exception {
        Method method = LlmQueryRewriter.class.getDeclaredMethod(
                "fallback", String.class, String.class);
        method.setAccessible(true);

        QueryRewriteResult result = (QueryRewriteResult) method.invoke(
                rewriter, "原始查询", "EMPTY_RESPONSE");

        assertThat(result.getPath()).isEqualTo(RewritePath.LLM_FALLBACK);
        assertThat(result.getFallbackReason()).isEqualTo("EMPTY_RESPONSE");
        assertThat(result.isEffectiveRewrite()).isFalse();
        assertThat(result.getRetrievalQueries()).containsExactly("原始查询");
    }
}
