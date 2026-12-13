package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** Case 级差异汇总。按 caseId 对齐两次运行。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalCaseDiffVO {

    private Integer improved;
    private Integer regressed;
    private Integer unchanged;
    private Integer added;
    private Integer missing;

    /** 回归 Case 样例，最多返回 20 条 */
    @Builder.Default
    private List<RegressedCase> regressedCases = new ArrayList<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RegressedCase {

        private Long caseId;
        private String query;
        private Integer baselineRank;
        private Integer currentRank;
    }
}
