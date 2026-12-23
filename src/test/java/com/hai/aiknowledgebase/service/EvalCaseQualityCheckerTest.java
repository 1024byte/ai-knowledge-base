package com.hai.aiknowledgebase.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 关键词泄露质检的阈值行为验证。 */
class EvalCaseQualityCheckerTest {

    private static final String CONTENT = """
            向量检索通过 embedding 模型把文本映射到高维空间，
            使用余弦相似度计算查询与切片的接近程度。
            当前版本 1.17.2 修复了并发写入时的索引错乱问题。
            """;

    @Test
    void rejectsQuestionCopyingLongPhrase() {
        // 连续复述原文 12 字以上
        EvalCaseQualityChecker.Result result =
                EvalCaseQualityChecker.check("向量检索通过 embedding 模型把文本映射到高维空间吗", CONTENT);
        assertTrue(result.rejected(), "连续复述原文长片段应被拒绝");
    }

    @Test
    void rejectsQuestionCopyingVersionNumber() {
        EvalCaseQualityChecker.Result result =
                EvalCaseQualityChecker.check("1.17.2 版本修复了什么问题", CONTENT);
        assertTrue(result.rejected(), "复述原文中的版本号会被 BM25 直接命中，应被拒绝");
        assertTrue(result.numberCopied());
    }

    @Test
    void passesRephrasedQuestion() {
        // 改写为上位概念提问，未照抄长短语
        EvalCaseQualityChecker.Result result =
                EvalCaseQualityChecker.check("怎么判断用户提问跟某段资料有多接近", CONTENT);
        assertFalse(result.rejected(), "同义改写的提问应通过质检");
    }

    @Test
    void passesBlankInput() {
        assertFalse(EvalCaseQualityChecker.check(null, CONTENT).rejected());
        assertFalse(EvalCaseQualityChecker.check("任意问题", null).rejected());
    }
}
