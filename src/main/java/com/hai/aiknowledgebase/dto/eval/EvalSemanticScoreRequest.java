package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 调用语义评分侧车的请求体。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalSemanticScoreRequest {

    private List<CaseItem> cases;

    /** 为空时由侧车使用默认指标集合 */
    private List<String> metrics;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CaseItem {
        private Long caseId;
        private String question;
        private String answer;
        private List<String> contexts;
        private String reference;
    }
}
