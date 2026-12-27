package com.hai.aiknowledgebase.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 问题反推的题型规则注入逻辑。
 *
 * <p>只覆盖纯文本拼装与题型规则读取：真正的模型调用在集成环境验证，
 * 这里保证"题型规则一定会被注入且不会残留占位符"。</p>
 */
class EvalCaseGeneratorTest {

    private static final String TEMPLATE = "基础规则\n\n{{type_rule}}";

    private PromptValueProvider providerReturningFallback() {
        PromptValueProvider provider = mock(PromptValueProvider.class);
        // DB 未配置时使用调用方传入的兜底文案，等价于线上首次部署
        when(provider.getText(anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        return provider;
    }

    private EvalCaseGenerator generator(PromptValueProvider provider) {
        return new EvalCaseGenerator(null, provider, null, null);
    }

    @Test
    void composeSystemPromptAppendsRuleWhenTemplateHasNoPlaceholder() {
        String result = EvalCaseGenerator.composeSystemPrompt("基础规则", "## 题型要求（对比型）");

        assertThat(result).isEqualTo("基础规则\n\n## 题型要求（对比型）");
    }

    @Test
    void composeSystemPromptReplacesPlaceholderInPlace() {
        String result = EvalCaseGenerator.composeSystemPrompt(TEMPLATE, "## 题型要求（多跳型）");

        assertThat(result).isEqualTo("基础规则\n\n## 题型要求（多跳型）");
    }

    @Test
    void composeSystemPromptDropsPlaceholderWhenNoRule() {
        assertThat(EvalCaseGenerator.composeSystemPrompt(TEMPLATE, null)).isEqualTo("基础规则");
        assertThat(EvalCaseGenerator.composeSystemPrompt("基础规则", null)).isEqualTo("基础规则");
    }

    @Test
    void typeRuleCoversSupportedTypesAndSkipsAuto() {
        EvalCaseGenerator generator = generator(providerReturningFallback());

        assertThat(generator.typeRule("process")).contains("题型要求（流程型）");
        assertThat(generator.typeRule("comparison")).contains("题型要求（对比型）");
        assertThat(generator.typeRule("multi-hop")).contains("题型要求（多跳型）");
        assertThat(generator.typeRule("negative-statement")).contains("题型要求（否定型）");
        assertThat(generator.typeRule("fact")).isNull();
        assertThat(generator.typeRule(null)).isNull();
    }

    @Test
    void generateQuestionDraftSkipsModelForBlankContent() {
        EvalCaseGenerator generator = generator(providerReturningFallback());

        assertThat(generator.generateQuestionDraft("  ", "comparison", 1L, "test")).isNull();
    }
}
