package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** 调用语义评分侧车的请求体。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalSemanticScoreRequest {

    private List<CaseItem> cases;

    /** 为空时由侧车使用默认指标集合 */
    private List<String> metrics;

    /**
     * 判官提示词覆写层：键为 {@code global} 或指标名，值为追加到 instruction 末尾的指令。
     *
     * <p>侧车只追加 instruction，不改 examples 与输出 schema；
     * 覆写内容会进入提示词指纹，改动后分数自动判为不可比。</p>
     */
    private Map<String, String> judgePrompts;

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
