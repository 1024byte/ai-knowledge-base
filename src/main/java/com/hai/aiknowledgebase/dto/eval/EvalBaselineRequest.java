package com.hai.aiknowledgebase.dto.eval;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 创建或修改基线请求体。 */
@Data
public class EvalBaselineRequest {

    private String name;
    private String remark;
    private List<String> tags = new ArrayList<>();
    private Boolean isDefault;
}
