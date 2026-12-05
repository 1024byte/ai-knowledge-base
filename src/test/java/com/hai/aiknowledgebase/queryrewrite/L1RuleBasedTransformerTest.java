package com.hai.aiknowledgebase.queryrewrite;

import com.hai.aiknowledgebase.dto.QueryRewriteResult;
import com.hai.aiknowledgebase.service.ChineseTokenizerService;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader;
import com.hai.aiknowledgebase.service.QueryRewriteConfigLoader.MappingRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class L1RuleBasedTransformerTest {

    @Mock
    private QueryRewriteConfigLoader configLoader;

    @Mock
    private KeywordsUtils keywordsUtils;

    @Mock
    private ChineseTokenizerService tokenizerService;

    private L1RuleBasedTransformer transformer;

    @BeforeEach
    void setUp() {
        lenient().when(configLoader.getNormalizeRules()).thenReturn(List.of(
                new MappingRule("讲稿", "讲义", false, 0.95)));
        lenient().when(configLoader.getExpandRules()).thenReturn(List.of(
                new MappingRule("专升本", " 3500词", true, 0.95),
                new MappingRule("API", " 接口", true, 0.90)));
        lenient().when(keywordsUtils.extractExcludeKeywords(anyString())).thenReturn(List.of());
        lenient().when(tokenizerService.tokenize(anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> {
                    String text = inv.getArgument(0);
                    if (text.contains("讲稿集")) return List.of("讲稿集");
                    if (text.contains("讲稿")) return List.of("讲稿");
                    if (text.contains("专升本")) return List.of("专升本");
                    return List.of();
                });

        transformer = new L1RuleBasedTransformer(configLoader, keywordsUtils, tokenizerService);
    }

    @Test
    @DisplayName("追加规则：命中后在原词后追加限定串")
    void shouldAppendForExpandRule() {
        QueryRewriteResult result = transformer.applyRuleRewrite("配置API");

        assertThat(result.getRewrittenQuery()).isEqualTo("配置API 接口");
        assertThat(result.getConfidence()).isEqualTo(0.90);
    }

    @Test
    @DisplayName("追加规则幂等：已包含追加串时不再重复追加")
    void shouldNotAppendTwice() {
        assertThat(transformer.applyRuleRewrite("API 接口").getRewrittenQuery()).isEqualTo("API 接口");
        assertThat(transformer.applyRuleRewrite("API接口").getRewrittenQuery()).isEqualTo("API接口");
        assertThat(transformer.applyRuleRewrite("专升本 3500词").getRewrittenQuery()).isEqualTo("专升本 3500词");
    }

    @Test
    @DisplayName("英文 key 按词边界匹配：OpenAPI / RAPID 不应被替换")
    void shouldRespectWordBoundary() {
        assertThat(transformer.applyRuleRewrite("OpenAPI 怎么用").getRewrittenQuery())
                .isEqualTo("OpenAPI 怎么用");
        assertThat(transformer.applyRuleRewrite("RAPID 开发").getRewrittenQuery())
                .isEqualTo("RAPID 开发");
    }

    @Test
    @DisplayName("英文 key 大小写不敏感，且保留原查询大小写")
    void shouldMatchIgnoreCase() {
        assertThat(transformer.applyRuleRewrite("api 文档").getRewrittenQuery())
                .isEqualTo("api 接口 文档");
    }

    @Test
    @DisplayName("归一化规则：讲稿 替换为 讲义")
    void shouldReplaceForNormalizeRule() {
        QueryRewriteResult result = transformer.applyRuleRewrite("讲稿在哪");

        assertThat(result.getRewrittenQuery()).isEqualTo("讲义在哪");
        assertThat(result.getConfidence()).isEqualTo(0.95);
    }

    @Test
    @DisplayName("中文 key 要求整词匹配：讲稿集 不应被替换")
    void shouldRequireWholeTokenForChinese() {
        assertThat(transformer.applyRuleRewrite("讲稿集下载").getRewrittenQuery())
                .isEqualTo("讲稿集下载");
    }

    @Test
    @DisplayName("无规则命中时保留原查询，置信度为 0.50")
    void shouldReturnOriginalWhenNoRuleHit() {
        QueryRewriteResult result = transformer.applyRuleRewrite("向量检索怎么用");

        assertThat(result.getRewrittenQuery()).isEqualTo("向量检索怎么用");
        assertThat(result.getConfidence()).isEqualTo(0.50);
    }
}
