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
}
