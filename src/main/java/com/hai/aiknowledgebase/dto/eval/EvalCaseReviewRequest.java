package com.hai.aiknowledgebase.dto.eval;

import lombok.Data;

import java.util.List;

/** 批量确认评测 Case 请求。 */
@Data
public class EvalCaseReviewRequest {

    private List<Long> caseIds;
}
