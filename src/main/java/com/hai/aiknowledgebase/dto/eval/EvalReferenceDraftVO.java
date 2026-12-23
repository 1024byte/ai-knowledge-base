package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 标准答案草稿；由前端填入编辑框，用户可继续修改后再保存。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalReferenceDraftVO {

    private String answer;
}
