package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * <h2>更新参数描述请求 DTO</h2>
 *
 * <p>仅修改 {@code param_metadata.description} 参数说明文案，不涉及参数值与生产检索行为。</p>
 */
@Data
public class ParamDescRequest {

    /** 参数键，如 rerank.maxDocs */
    @NotBlank(message = "参数键不能为空")
    private String paramKey;

    /** 参数说明文案，1~500 字 */
    @NotBlank(message = "参数描述不能为空")
    @Size(max = 500, message = "参数描述最多 500 字")
    private String description;
}
