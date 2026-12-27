package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 问题草稿；由前端填入问题编辑框，用户可继续修改后再保存。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalQueryDraftVO {

    private String query;

    /** 本次出题使用的题型（已归一化）；null 表示自动/事实型，前端可据此回填题型下拉 */
    private String caseType;
}
