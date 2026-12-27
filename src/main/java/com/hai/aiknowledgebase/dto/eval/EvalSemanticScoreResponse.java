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
    /** 旧口径 16 位摘要，仅保留展示 */
    private String promptHash;
    /** 64 位判官提示词指纹（sha256），可比性以此为准 */
    private String promptFingerprint;
    /** 指纹口径版本，如 prompt-v2 */
    private String fingerprintVersion;
    /** 逐指标逐提示词摘要：定位是哪一个提示词变化导致指纹不同 */
    private Map<String, Map<String, String>> metricPromptHashes;
    private String ragasVersion;
    private Long elapsedMs;

    @Data
    public static class CaseResult {
        private Long caseId;
        private Map<String, Double> scores;
        private String error;
    }
}
