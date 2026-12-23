package com.hai.aiknowledgebase.dto.eval;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 语义评分侧车返回体；判官元数据用于跨版本可比性校验。 */
@Data
public class EvalSemanticScoreResponse {

    private List<CaseResult> results;
    private String judgeModel;
    private String judgeVersion;
    private String promptHash;
    private String ragasVersion;
    private Long elapsedMs;

    @Data
    public static class CaseResult {
        private Long caseId;
        private Map<String, Double> scores;
        private String error;
    }
}
