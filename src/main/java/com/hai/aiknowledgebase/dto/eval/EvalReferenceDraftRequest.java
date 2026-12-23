package com.hai.aiknowledgebase.dto.eval;

import lombok.Data;

import java.util.List;

/** 请求 LLM 生成标准答案草稿；只返回文本，不落库。 */
@Data
public class EvalReferenceDraftRequest {

    private String query;

    /** 优先使用显式标注的证据切片 */
    private List<Long> relevantChunkIds;

    /** 未选切片时，从所关联文档中取前若干切片作为依据 */
    private List<Long> relevantDocumentIds;
}
