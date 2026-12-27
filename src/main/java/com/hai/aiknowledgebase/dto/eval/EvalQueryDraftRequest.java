package com.hai.aiknowledgebase.dto.eval;

import lombok.Data;

import java.util.List;

/** 请求 LLM 依据证据切片反推评测问题；只返回文本，不落库。 */
@Data
public class EvalQueryDraftRequest {

    /** 反推出题的唯一依据：用户显式标注的证据切片 */
    private List<Long> relevantChunkIds;

    /**
     * 出题题型：process / comparison / multi-hop / negative-statement；
     * 为空或 fact 表示自动（沿用单点事实型规则，保持原有行为）。
     */
    private String caseType;
}
